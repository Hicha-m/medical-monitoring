package com.medmon.web;

import com.medmon.modele.Acquittement;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.Conservation;
import com.medmon.securite.Droit;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.medmon.web.Http.actionAutorisee;
import static com.medmon.web.Http.methodeLecture;
import static com.medmon.web.Http.parametres;
import static com.medmon.web.Http.repondreJson;
import static com.medmon.web.Http.TAILLE_MAX_FORMULAIRE;

/**
 * Alertes et leur prise en compte.
 * <ul>
 *   <li>{@code GET /api/alertes/actives}, {@code /api/alertes/recentes?heures=24} : y compris celles qui ne sont pas
 *       encore en base (ADR 0033)</li>
 *   <li>{@code GET /api/alertes/contexte?id=N} : mesures autour d'une alerte</li>
 *   <li>{@code POST /api/alertes/acquitter}, {@code GET /api/acquittements}</li>
 *   <li>{@code GET /api/escalades} : alertes restées sans réponse (ADR 0023)</li>
 * </ul>
 */
final class RoutesAlertes {
    private final Acces acces;
    private final SourcesWeb sources;

    RoutesAlertes(Acces acces, SourcesWeb sources) {
        this.acces = acces;
        this.sources = sources;
    }

    void installer(HttpsServer serveur) {
        serveur.createContext("/api/alertes/actives", acces.protege(this::alertesActives));
        serveur.createContext("/api/alertes/recentes", acces.protege(this::alertesRecentes));
        serveur.createContext("/api/alertes/contexte", acces.protege(this::contexteAlerte));
        serveur.createContext("/api/alertes/acquitter", acces.protege(Droit.ACQUITTER, this::acquitter));
        serveur.createContext("/api/acquittements", acces.protege(this::acquittements));
        serveur.createContext("/api/escalades", acces.protege(this::escalades));
    }

    private void alertesActives(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, Json.alertes(avecNonEnregistrees(true, sources.alertes::actives)));
    }

    private void alertesRecentes(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        Map<String, String> p = parametres(ex.getRequestURI().getRawQuery());
        int heures;
        try {
            heures = Integer.parseInt(p.getOrDefault("heures", "24"));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'heures' doit être un entier"));
            return;
        }
        if (heures < 1 || heures > 168) {
            repondreJson(ex, 400, Json.erreur("'heures' doit être entre 1 et 168"));
            return;
        }
        Instant depuis = Instant.now().minus(Duration.ofHours(heures));
        repondreJson(ex, 200, Json.alertes(avecNonEnregistrees(false, () -> sources.alertes.recentes(depuis))));
    }

    /**
     * Les alertes de la base, précédées de celles qui n'y sont pas encore. La mémoire est lue <b>avant</b> la base :
     * une alerte enregistrée entre les deux lectures est dans les deux (on garde celle de la base), jamais dans aucune.
     */
    private List<Alerte> avecNonEnregistrees(boolean activesSeulement,
            Supplier<List<Alerte>> base) {
        var enAttente = sources.alertesNonEnregistrees.get();
        var enBase = base.get();
        if (enAttente.isEmpty()) return enBase;
        var connues = new HashSet<List<Object>>();
        for (var a : enBase) connues.add(identite(a));
        var toutes = new ArrayList<Alerte>();
        for (var a : enAttente) {
            if ((a.estActive() || !activesSeulement) && !connues.contains(identite(a))) toutes.add(a);
        }
        toutes.addAll(enBase);
        return toutes;
    }

    /** Ce qui reconnaît une alerte avant et après avoir reçu son id (à la milliseconde, comme la page). */
    private static List<Object> identite(Alerte a) {
        return List.of(a.patientId(), a.type(), a.niveau(), a.gravite(), a.debut().toEpochMilli());
    }

    /** GET /api/alertes/contexte?id=N : l'alerte et les mesures de tous les paramètres 5 min avant et après. */
    private void contexteAlerte(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        long id;
        try {
            id = Long.parseLong(parametres(ex.getRequestURI().getRawQuery()).getOrDefault("id", ""));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'id' doit être un entier"));
            return;
        }
        var a = sources.alertes.parId(id).orElse(null);
        if (a == null) {
            repondreJson(ex, 404, Json.erreur("alerte inconnue"));
            return;
        }
        Instant de = a.debut().minus(Conservation.AUTOUR_ALERTE);
        Instant a2 = a.debut().plus(Conservation.AUTOUR_ALERTE);
        List<Mesure> l = sources.mesures.contexte(id);
        boolean capture = !l.isEmpty();
        if (!capture) {
            // Pas encore copié (moins de 10 min) : on lit le détail courant.
            l = new ArrayList<>();
            for (TypeParametre t : TypeParametre.values()) l.addAll(sources.mesures.historique(a.patientId(), t, de, a2));
        }
        List<Mesure> autour = l.stream().filter(m -> !m.horodatage().isBefore(de) && !m.horodatage().isAfter(a2)).toList();
        repondreJson(ex, 200, "{\"alerte\":" + Json.alerte(a) + ",\"garde\":" + capture
                + ",\"mesures\":" + Json.mesures(autour) + "}");
    }

    /**
     * POST /api/alertes/acquitter (id=...) : le soignant connecté prend l'alerte en compte. Enregistré en base,
     * noté au journal d'audit et diffusé à tous les écrans. Exige l'en-tête {@code X-Medmon-Action} : un autre
     * site ne peut pas l'envoyer sans requête préalable CORS (refusée), en plus du cookie SameSite=Strict.
     */
    private void acquitter(HttpExchange ex) throws IOException {
        if (!actionAutorisee(ex)) return;
        var t = acces.traces();
        if (t == null) {
            repondreJson(ex, 503, Json.erreur("acquittement indisponible"));
            return;
        }
        byte[] corps = ex.getRequestBody().readNBytes(TAILLE_MAX_FORMULAIRE + 1);
        long id;
        try {
            id = Long.parseLong(parametres(new String(corps, StandardCharsets.UTF_8)).getOrDefault("id", ""));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'id' doit être un entier"));
            return;
        }
        String qui = acces.utilisateur(ex);
        Instant maintenant = Instant.now();
        if (!t.acquitter(id, qui, maintenant)) {
            repondreJson(ex, 409, Json.erreur("alerte inconnue, terminée ou déjà acquittée"));
            return;
        }
        var acquittement = new Acquittement(id, qui, maintenant);
        sources.surAcquittement.accept(id);
        acces.noterAudit(ex, qui, "ACQUITTEMENT", "alerte " + id);
        sources.diffuseur.publierAcquittement(acquittement);
        repondreJson(ex, 200, Json.acquittement(acquittement));
    }

    private void acquittements(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var t = acces.traces();
        repondreJson(ex, 200, t == null ? "[]"
                : Json.tableau(List.copyOf(t.acquittementsActifs().values()), Json::acquittement));
    }

    /** GET /api/escalades : alertes escaladées et toujours sans acquittement. */
    private void escalades(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, sources.escalades.get());
    }
}
