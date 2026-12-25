package com.medmon.web;

import com.medmon.modele.AgregatMinute;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.medmon.web.Http.methodeLecture;
import static com.medmon.web.Http.parametres;
import static com.medmon.web.Http.repondreJson;

/**
 * Mesures : dernières valeurs, courbes récentes, historique et résumés.
 * <ul>
 *   <li>{@code GET /api/dernieres} et {@code GET /api/recentes} : lues en mémoire, au chargement d'un écran</li>
 *   <li>{@code GET /api/historique?patient=PAT-001&type=FREQUENCE_CARDIAQUE&minutes=10} : mesures</li>
 *   <li>{@code GET /api/tendance?patient=PAT-001&type=SATURATION_OXYGENE&heures=48} : résumés par minute
 *       (min, max, moyenne), disponibles après la purge des mesures brutes (ADR 0014) ; {@code pas=15} les
 *       regroupe par 15 minutes</li>
 *   <li>{@code GET /api/liaison?patient=...} : mesures reçues et perdues</li>
 * </ul>
 */
final class RoutesMesures {
    private final Acces acces;
    private final SourcesWeb sources;

    RoutesMesures(Acces acces, SourcesWeb sources) {
        this.acces = acces;
        this.sources = sources;
    }

    void installer(HttpsServer serveur) {
        serveur.createContext("/api/dernieres", acces.protege(this::dernieres));
        serveur.createContext("/api/recentes", acces.protege(this::recentes));
        serveur.createContext("/api/historique", acces.protege(this::historique));
        serveur.createContext("/api/tendance", acces.protege(this::tendance));
        serveur.createContext("/api/liaison", acces.protege(this::liaison));
    }

    private static final int MINUTES_MAX = 24 * 60;

    /** GET /api/dernieres : dernière mesure de chaque patient et paramètre (mémoire, aucune requête en base). */
    private void dernieres(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, Json.mesures(sources.dernieres.get()));
    }

    /**
     * GET /api/recentes?secondes=60 : courbes récentes de tous les patients surveillés, en une réponse
     * (mémoire, aucune requête en base). Remplace les ≈ 6 requêtes /api/historique par carte au chargement (P-01).
     */
    private void recentes(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        FenetreRecente f = sources.fenetre;
        if (f == null) {
            repondreJson(ex, 200, "[]");
            return;
        }
        long secondes;
        try {
            secondes = Long.parseLong(parametres(ex.getRequestURI().getRawQuery()).getOrDefault("secondes", "60"));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'secondes' doit être un entier"));
            return;
        }
        if (secondes < 1 || secondes > f.duree().toSeconds()) {
            repondreJson(ex, 400, Json.erreur("'secondes' doit être entre 1 et " + f.duree().toSeconds()));
            return;
        }
        Set<String> surveilles = new HashSet<>();
        for (Mesure m : sources.dernieres.get()) surveilles.add(m.patientId());
        repondreJson(ex, 200, f.json(Instant.now().minusSeconds(secondes), surveilles.isEmpty() ? null : surveilles));
    }

    private void historique(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        Map<String, String> p = parametres(ex.getRequestURI().getRawQuery());
        String patient = p.get("patient");
        if (patient == null || patient.isBlank()) {
            repondreJson(ex, 400, Json.erreur("paramètre 'patient' obligatoire"));
            return;
        }
        TypeParametre type;
        try {
            type = TypeParametre.valueOf(p.getOrDefault("type", TypeParametre.FREQUENCE_CARDIAQUE.name()));
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur("type inconnu : " + p.get("type")));
            return;
        }
        int minutes;
        try {
            minutes = Integer.parseInt(p.getOrDefault("minutes", "10"));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'minutes' doit être un entier"));
            return;
        }
        if (minutes < 1 || minutes > MINUTES_MAX) {
            repondreJson(ex, 400, Json.erreur("'minutes' doit être entre 1 et " + MINUTES_MAX));
            return;
        }
        Instant maintenant = Instant.now();
        String json = sources.lireEnBase(() -> Json.mesures(
                sources.mesures.historique(patient, type, maintenant.minus(Duration.ofMinutes(minutes)), maintenant)));
        if (json == null) repondreJson(ex, 503, Json.erreur("base occupée, réessayer"));
        else repondreJson(ex, 200, json);
    }

    /** Résumés par minute sur plusieurs heures : au plus 30 jours (≈ 43 000 points par paramètre). */
    private void tendance(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        Map<String, String> p = parametres(ex.getRequestURI().getRawQuery());
        String patient = p.get("patient");
        if (patient == null || patient.isBlank()) {
            repondreJson(ex, 400, Json.erreur("paramètre 'patient' obligatoire"));
            return;
        }
        TypeParametre type;
        int heures;
        try {
            type = TypeParametre.valueOf(p.getOrDefault("type", TypeParametre.FREQUENCE_CARDIAQUE.name()));
            heures = Integer.parseInt(p.getOrDefault("heures", "24"));
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur("'type' ou 'heures' invalide"));
            return;
        }
        if (heures < 1 || heures > 30 * 24) {
            repondreJson(ex, 400, Json.erreur("'heures' doit être entre 1 et " + 30 * 24));
            return;
        }
        int pas;
        try {
            pas = Integer.parseInt(p.getOrDefault("pas", "1"));
        } catch (NumberFormatException e) {
            pas = 0;
        }
        if (pas < 1 || pas > 24 * 60) {
            repondreJson(ex, 400, Json.erreur("'pas' : minutes par point, entre 1 et " + 24 * 60));
            return;
        }
        Duration groupe = Duration.ofMinutes(pas);
        Instant maintenant = Instant.now();
        Instant depuis = maintenant.minus(Duration.ofHours(heures));
        String json = sources.lireEnBase(() -> {
            List<AgregatMinute> l = new ArrayList<>(
                    sources.mesures.tendance(patient, type, depuis, maintenant));
            if (groupe.toMinutes() >= 60) {
                // Au-delà du budget de stockage, il ne reste que les résumés par heure (ADR 0016) : ils complètent le début.
                Instant premiere = l.isEmpty() ? maintenant : l.getFirst().minute();
                l.addAll(0, sources.mesures.tendanceHoraire(patient, type, depuis, maintenant).stream()
                        .filter(a -> !a.minute().plus(Duration.ofHours(1)).isAfter(premiere)).toList());
            }
            return Json.agregats(AgregatMinute.regrouper(l, groupe));
        });
        if (json == null) repondreJson(ex, 503, Json.erreur("base occupée, réessayer"));
        else repondreJson(ex, 200, json);
    }

    /** GET /api/liaison?patient=ID : mesures reçues et perdues par le moniteur du patient ({@code null} : non numérotées). */
    private void liaison(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String patient = parametres(ex.getRequestURI().getRawQuery()).get("patient");
        if (patient == null) {
            repondreJson(ex, 400, Json.erreur("'patient' est obligatoire"));
            return;
        }
        var s = sources.sequences;
        repondreJson(ex, 200, s == null ? "null" : s.duPatient(patient).map(Json::liaison).orElse("null"));
    }
}
