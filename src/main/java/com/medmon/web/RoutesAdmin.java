package com.medmon.web;

import com.medmon.modele.Revocation;
import com.medmon.persistance.PersistanceException;
import com.medmon.reception.RegistreRevocations;
import com.medmon.reception.ServeurReception;
import com.medmon.securite.Authentification;
import com.medmon.securite.Droit;
import com.medmon.securite.MotsDePasse;
import com.medmon.securite.Role;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * API de la page d'administration, réservée au rôle ADMIN. Aucune donnée de patient n'y passe.
 * <ul>
 *   <li>{@code GET /api/admin/comptes} ; {@code POST /api/admin/comptes/enregistrer} (identifiant, role,
 *       nouveauMotDePasse=1) ; {@code POST /api/admin/comptes/supprimer} (identifiant)</li>
 *   <li>{@code GET /api/admin/appareils} : connectés et révoqués ; {@code POST /api/admin/appareils/revoquer}
 *       (appareil, serie facultative, motif) ; {@code POST /api/admin/appareils/retablir} (appareil, serie)</li>
 * </ul>
 * Chaque action est notée au journal d'audit et s'applique sans redémarrage.
 */
final class RoutesAdmin {
    private final Acces acces;
    private final Authentification auth;
    private final ServeurReception reception;
    private final RegistreRevocations revocations;
    private final Runnable verifierSessions;

    /**
     * @param verifierSessions coupe tout de suite les écrans d'un compte supprimé ou dont le rôle change
     */
    RoutesAdmin(Acces acces, ServeurReception reception, RegistreRevocations revocations, Runnable verifierSessions) {
        this.acces = acces;
        this.auth = Objects.requireNonNull(acces.authentification(), "authentification");
        this.reception = reception;
        this.revocations = revocations;
        this.verifierSessions = verifierSessions;
    }

    void installer(HttpsServer serveur) {
        lecture(serveur, "/api/admin/comptes", this::comptes);
        lecture(serveur, "/api/admin/appareils", this::appareils);
        action(serveur, "/api/admin/comptes/enregistrer", this::enregistrerCompte);
        action(serveur, "/api/admin/comptes/supprimer", this::supprimerCompte);
        action(serveur, "/api/admin/appareils/revoquer", this::revoquer);
        action(serveur, "/api/admin/appareils/retablir", this::retablir);
    }

    @FunctionalInterface
    private interface Action {
        /** @return le JSON de la réponse */
        String executer(HttpExchange ex, Map<String, String> champs);
    }

    private void lecture(HttpsServer serveur, String chemin, java.util.function.Supplier<String> source) {
        serveur.createContext(chemin, acces.protege(Droit.ADMINISTRER, ex -> {
            if (Http.methodeLecture(ex)) Http.repondreJson(ex, 200, source.get());
        }));
    }

    private void action(HttpsServer serveur, String chemin, Action action) {
        serveur.createContext(chemin, acces.protege(Droit.ADMINISTRER, ex -> executer(ex, action)));
    }

    private static void executer(HttpExchange ex, Action action) throws IOException {
        if (!Http.actionAutorisee(ex)) return;
        try {
            Http.repondreJson(ex, 200, action.executer(ex, Http.formulaire(ex)));
        } catch (IllegalArgumentException e) {
            Http.repondreJson(ex, 400, Json.erreur(e.getMessage()));
        }
    }

    private String comptes() {
        return Json.tableau(auth.comptes(), c -> "{\"identifiant\":" + Json.texte(c.identifiant())
                + ",\"role\":" + Json.texte(c.role().name()) + ",\"roleLibelle\":" + Json.texte(c.role().libelle()) + "}");
    }

    /** Le mot de passe est tiré par le serveur et renvoyé une seule fois : l'administrateur n'a pas à en inventer un faible. */
    private String enregistrerCompte(HttpExchange ex, Map<String, String> champs) {
        String id = champs.getOrDefault("identifiant", "").strip();
        Role role = Role.lire(champs.getOrDefault("role", ""));
        String qui = acces.utilisateur(ex);
        if (id.equals(qui) && role != Role.ADMIN) throw new IllegalArgumentException("impossible de retirer son propre rôle d'administrateur");
        boolean existe = auth.comptes().stream().anyMatch(c -> c.identifiant().equals(id));
        String motDePasse = !existe || "1".equals(champs.get("nouveauMotDePasse")) ? MotsDePasse.aleatoire(14) : null;
        auth.enregistrerCompte(id, role, motDePasse == null ? null : motDePasse.toCharArray());
        verifierSessions.run();
        acces.noterAudit(ex, qui, existe ? "COMPTE_MODIFIE" : "COMPTE_CREE",
                id + " (" + role.name() + (existe && motDePasse != null ? ", nouveau mot de passe" : "") + ")");
        return "{\"identifiant\":" + Json.texte(id) + ",\"motDePasse\":" + Json.texte(motDePasse) + "}";
    }

    private String supprimerCompte(HttpExchange ex, Map<String, String> champs) {
        String id = champs.getOrDefault("identifiant", "").strip();
        String qui = acces.utilisateur(ex);
        if (id.equals(qui)) throw new IllegalArgumentException("impossible de supprimer son propre compte");
        auth.supprimerCompte(id);
        verifierSessions.run();
        acces.noterAudit(ex, qui, "COMPTE_SUPPRIME", id);
        return "{}";
    }

    private String appareils() {
        return "{\"connectes\":" + Json.tableau(reception.liaisons(), l -> "{\"appareil\":" + Json.texte(l.appareilId())
                + ",\"perdues\":" + reception.sequences().deLAppareil(l.appareilId())
                        .map(s -> Long.toString(s.perdues())).orElse("null")
                + ",\"serie\":" + Json.texte(l.serie()) + ",\"expiration\":" + Json.instant(l.expiration())
                + ",\"depuis\":" + Json.instant(l.depuis()) + ",\"adresse\":" + Json.texte(l.adresse()) + "}")
                + ",\"revoques\":" + Json.tableau(revocations.liste(), r -> "{\"appareil\":" + Json.texte(r.appareilId())
                + ",\"serie\":" + Json.texte(r.serie()) + ",\"motif\":" + Json.texte(r.motif())
                + ",\"par\":" + Json.texte(r.par()) + ",\"le\":" + Json.instant(r.le()) + "}") + "}";
    }

    private String revoquer(HttpExchange ex, Map<String, String> champs) {
        String serie = champs.getOrDefault("serie", "").strip();
        String motif = champs.getOrDefault("motif", "").strip();
        String qui = acces.utilisateur(ex);
        Revocation r = new Revocation(champs.getOrDefault("appareil", "").strip(), serie.isEmpty() ? Revocation.TOUS : serie,
                motif.substring(0, Math.min(200, motif.length())), qui, Instant.now());
        boolean enregistree = true;
        try {
            if (!revocations.revoquer(r)) throw new IllegalArgumentException("ce certificat est déjà révoqué");
        } catch (PersistanceException e) {
            enregistree = false;   // l'appareil est coupé quand même ; l'administrateur doit le savoir
        }
        acces.noterAudit(ex, qui, "APPAREIL_REVOQUE", detail(r.appareilId(), r.serie()) + (motif.isEmpty() ? "" : " : " + r.motif()));
        return "{\"enregistree\":" + enregistree + "}";
    }

    private String retablir(HttpExchange ex, Map<String, String> champs) {
        String appareil = champs.getOrDefault("appareil", "").strip();
        String serie = champs.getOrDefault("serie", Revocation.TOUS).strip();
        if (!revocations.retablir(appareil, serie)) throw new IllegalArgumentException("révocation inconnue");
        acces.noterAudit(ex, acces.utilisateur(ex), "APPAREIL_RETABLI", detail(appareil, serie));
        return "{}";
    }

    private static String detail(String appareil, String serie) {
        return appareil + (serie.equals(Revocation.TOUS) ? " (tous ses certificats)" : " (certificat " + serie + ")");
    }
}
