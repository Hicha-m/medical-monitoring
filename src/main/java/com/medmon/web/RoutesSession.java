package com.medmon.web;

import com.medmon.modele.EntreeAudit;
import com.medmon.securite.Authentification;
import com.medmon.securite.Droit;
import com.medmon.securite.PourJournal;
import com.medmon.securite.Role;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import static com.medmon.web.Http.methodeLecture;
import static com.medmon.web.Http.origineAutorisee;
import static com.medmon.web.Http.parametres;
import static com.medmon.web.Http.rediriger;
import static com.medmon.web.Http.repondreJson;
import static com.medmon.web.Http.repondreTexte;
import static com.medmon.web.Http.TAILLE_MAX_FORMULAIRE;

/**
 * Connexion des soignants, compte connecté, et ce qui sert à surveiller le poste lui-même.
 * <ul>
 *   <li>{@code POST /api/connexion}, {@code POST /api/deconnexion}</li>
 *   <li>{@code GET /api/session} : compte, rôle et droits</li>
 *   <li>{@code GET /api/audit} : journal d'audit (administrateur)</li>
 *   <li>{@code GET /api/sante} : compteurs de fonctionnement, sans connexion</li>
 * </ul>
 */
final class RoutesSession {
    private static final Logger LOG = Logger.getLogger(RoutesSession.class.getName());

    private final Acces acces;
    private final SourcesWeb sources;

    RoutesSession(Acces acces, SourcesWeb sources) {
        this.acces = acces;
        this.sources = sources;
    }

    void installer(HttpsServer serveur) {
        serveur.createContext("/api/connexion", Acces.publique(this::connexion));
        serveur.createContext("/api/deconnexion", Acces.publique(this::deconnexion));
        serveur.createContext("/api/session", acces.protege(null, this::session));
        serveur.createContext("/api/audit", acces.protege(Droit.ADMINISTRER, this::journalAudit));
        serveur.createContext("/api/sante", Acces.publique(this::sante));   // compteurs seulement, aucune donnée patient
    }

    /** POST /api/connexion (formulaire identifiant + motdepasse) : ouvre une session et redirige vers /. */
    private void connexion(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            ex.getResponseHeaders().set("Allow", "POST");
            repondreTexte(ex, 405, "méthode non autorisée");
            return;
        }
        Authentification auth = acces.authentification();
        if (auth == null) {
            rediriger(ex, "/");
            return;
        }
        if (!origineAutorisee(ex)) {
            repondreTexte(ex, 403, "origine refusée");
            return;
        }
        byte[] corps = ex.getRequestBody().readNBytes(TAILLE_MAX_FORMULAIRE + 1);
        if (corps.length > TAILLE_MAX_FORMULAIRE) {
            repondreTexte(ex, 413, "formulaire trop long");
            return;
        }
        Map<String, String> f = parametres(new String(corps, StandardCharsets.UTF_8));
        Authentification.Resultat r = auth.connecter(f.getOrDefault("identifiant", "").strip(),
                f.getOrDefault("motdepasse", "").toCharArray(), acces.adresseClient(ex));
        switch (r) {
            case Authentification.Resultat.Reussie(String jeton) -> {
                auth.deconnecter(acces.jetonSession(ex));   // reconnexion : l'ancienne session ne sert plus
                // Sans Max-Age : le serveur décide de la fin, et le navigateur oublie le cookie en se fermant (ADR 0039).
                ex.getResponseHeaders().add("Set-Cookie", Acces.COOKIE_SESSION + "=" + jeton
                        + "; Path=/; Secure; HttpOnly; SameSite=Strict");
                String qui = PourJournal.nettoyer(f.get("identifiant"));
                LOG.info(() -> "connexion de « " + qui + " »");
                acces.noterAudit(ex, qui, "CONNEXION", null);
                rediriger(ex, "/");
            }
            case Authentification.Resultat.Refusee() -> {
                String qui = PourJournal.nettoyer(f.get("identifiant"));
                LOG.warning(() -> "connexion refusée pour « " + qui + " » depuis "
                        + acces.adresseClient(ex));
                acces.noterAudit(ex, qui, "CONNEXION_REFUSEE", "identifiants invalides");
                rediriger(ex, "/connexion.html?erreur=identifiants");
            }
            case Authentification.Resultat.Bloquee(var reste) -> {
                acces.noterAudit(ex, PourJournal.nettoyer(f.get("identifiant")), "CONNEXION_REFUSEE",
                        "compte bloqué après trop d'échecs");
                rediriger(ex, "/connexion.html?erreur=bloque");
            }
        }
    }

    /** POST /api/deconnexion : ferme la session et renvoie vers la page de connexion. */
    private void deconnexion(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            ex.getResponseHeaders().set("Allow", "POST");
            repondreTexte(ex, 405, "méthode non autorisée");
            return;
        }
        Authentification auth = acces.authentification();
        if (auth != null) {
            String qui = auth.session(acces.jetonSession(ex)).orElse(null);
            auth.deconnecter(acces.jetonSession(ex));
            if (qui != null) acces.noterAudit(ex, qui, "DECONNEXION", null);
        }
        ex.getResponseHeaders().add("Set-Cookie", Acces.COOKIE_SESSION + "=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Strict");
        rediriger(ex, "/connexion.html");
    }

    /**
     * GET /api/session : compte connecté, son rôle, ses droits, et ecranSeul quand la session est terminée (ADR 0039). Si la connexion n'est pas exigée, l'identifiant et le
     * rôle sont nuls et les droits sont ceux d'un médecin (poste de démonstration ouvert).
     */
    private void session(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        Authentification auth = acces.authentification();
        Authentification.Compte c = acces.compte(ex).orElse(null);
        if (auth != null && c == null) {   // session fermée entre-temps
            Acces.refuserSansSession(ex);
            return;
        }
        Role role = c == null ? null : c.role();
        repondreJson(ex, 200, "{\"identifiant\":" + Json.texte(c == null ? null : c.identifiant())
                + ",\"role\":" + Json.texte(role == null ? null : role.name())
                + ",\"droits\":" + Json.tableau(List.copyOf(c == null ? Role.MEDECIN.droits() : c.droits()),
                        d -> Json.texte(d.name()))
                + ",\"ecranSeul\":" + (c != null && c.ecranSeul()) + "}");
    }

    private void journalAudit(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var t = acces.traces();
        repondreJson(ex, 200, t == null ? "[]" : Json.tableau(t.audit(200), e -> Json.audit(sansDonneeDeSante(e))));
    }

    /**
     * Le journal est lu par l'administrateur, qui n'a pas accès aux patients : des messages du SIH (admission, sortie,
     * décès...), il ne voit que le numéro de séjour, ni la pathologie ni l'issue.
     */
    private static EntreeAudit sansDonneeDeSante(EntreeAudit e) {
        if (!"SIH".equals(e.utilisateur()) || e.detail() == null) return e;
        String sejour = e.detail().split("[,(:]", 2)[0].strip();
        return new EntreeAudit(e.horodatage(), e.utilisateur(), e.action(), sejour, e.adresse());
    }

    /** 503 quand le poste ne remplit plus son rôle : un superviseur externe n'a que le code HTTP à regarder. */
    private void sante(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String json = sources.etatSante.get();
        repondreJson(ex, json.contains("\"statut\":\"PANNE\"") ? 503 : 200, json);
    }
}
