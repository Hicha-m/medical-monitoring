package com.medmon.web;

import com.medmon.modele.EntreeAudit;
import com.medmon.persistance.TraceRepository;
import com.medmon.securite.Authentification;
import com.medmon.securite.Droit;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import static com.medmon.web.Http.envoyer;
import static com.medmon.web.Http.repondreJson;

/**
 * Qui a le droit de faire quoi (ADR 0007, ADR 0019). Chaque route passe par {@link #protege} : session valable, puis droit
 * du rôle, vérifiés ici, sur le serveur, à chaque requête. Note aussi au journal d'audit.
 */
final class Acces {
    private static final Logger LOG = Logger.getLogger(Acces.class.getName());

    /**
     * Préfixe {@code __Host-} : le navigateur n'accepte ce cookie que s'il est Secure, posé par ce même hôte,
     * pour Path=/ et sans Domain. Un sous-domaine ou une page HTTP ne peut ni le lire ni l'écraser.
     */
    static final String COOKIE_SESSION = "__Host-medmon_session";

    /** Fichiers servis sans connexion : la page de connexion et ce dont elle a besoin. */
    private static final Set<String> FICHIERS_PUBLICS = Set.of(
            "/connexion.html", "/connexion.css", "/connexion.js", "/favicon.svg",
            "/appli.webmanifest", "/icone-192.png", "/icone-512.png",   // lus sans cookie par le navigateur
            "/polices/ibm-plex-sans-latin-400-normal.woff2", "/polices/ibm-plex-sans-latin-600-normal.woff2");

    private volatile Authentification authentification;

    /** Adresses des mandataires inverses (Caddy...) dont on croit l'en-tête X-Forwarded-For. Vide = aucun. */
    private volatile Set<String> proxysDeConfiance = Set.of();

    /** Acquittements et journal d'audit (null : acquittement serveur indisponible, ex. tests). */
    private volatile TraceRepository traces;

    void exigerConnexion(Authentification authentification) {
        this.authentification = Objects.requireNonNull(authentification, "authentification");
    }

    void definirProxysDeConfiance(Set<String> adresses) {
        this.proxysDeConfiance = Set.copyOf(adresses);
    }

    void definirTraces(TraceRepository traces) {
        this.traces = Objects.requireNonNull(traces, "traces");
    }

    /** null : la connexion n'est pas exigée (démonstration, tests). */
    Authentification authentification() { return authentification; }

    /** null : ni acquittement ni journal d'audit. */
    TraceRepository traces() { return traces; }

    @FunctionalInterface
    interface Traitement {
        void traiter(HttpExchange ex) throws IOException;
    }

    /** Route qui montre des données de patients. */
    HttpHandler protege(Traitement t) { return protege(Droit.CONSULTER, t); }

    /**
     * Route réservée aux comptes qui ont ce droit (si la connexion est exigée). Vérifié ici, sur le serveur, à chaque
     * requête : cacher un bouton dans la page ne protège rien.
     *
     * @param droit null : une session suffit, quel que soit le rôle
     */
    HttpHandler protege(Droit droit, Traitement t) {
        return publique(ex -> {
            if (authentification == null) {
                if (droit == Droit.ADMINISTRER) {   // sans connexion, personne n'est administrateur
                    repondreJson(ex, 403, Json.erreur("administration fermée : la connexion n'est pas exigée"));
                    return;
                }
            } else if (!FICHIERS_PUBLICS.contains(ex.getRequestURI().getPath())) {
                Authentification.Compte c = compte(ex).orElse(null);
                if (c == null) {
                    refuserSansSession(ex);
                    return;
                }
                if (droit != null && !c.peut(droit) && c.role().peut(droit)) {
                    // Ni une faute ni une intrusion : la page demande le mot de passe sans quitter l'écran (ADR 0039).
                    repondreJson(ex, 401, "{\"erreur\":\"session terminée : reconnectez-vous pour agir\",\"ecranSeul\":true}");
                    return;
                }
                if (droit != null && !c.peut(droit)) {
                    noterAudit(ex, c.identifiant(), "ACCES_REFUSE", ex.getRequestURI().getPath());
                    repondreJson(ex, 403, Json.erreur("réservé à un autre rôle que « " + c.role().libelle() + " »"));
                    return;
                }
            }
            t.traiter(ex);
        });
    }

    /** Page ou fichier HTML : redirection vers la connexion ; API et flux SSE : 401. */
    static void refuserSansSession(HttpExchange ex) throws IOException {
        String chemin = ex.getRequestURI().getPath();
        if (chemin.equals("/") || chemin.endsWith(".html")) {
            ex.getResponseHeaders().set("Location", "/connexion.html");
            envoyer(ex, 303, new byte[0]);
        } else {
            repondreJson(ex, 401, Json.erreur("connexion requise"));
        }
    }

    /** Journalise les erreurs, ajoute les en-têtes de sécurité et garantit la fermeture de l'échange. */
    static HttpHandler publique(Traitement t) {
        return ex -> {
            try (ex) {
                var h = ex.getResponseHeaders();
                h.set("X-Content-Type-Options", "nosniff");
                h.set("Strict-Transport-Security", "max-age=31536000");   // HTTPS seulement, même plus tard
                h.set("X-Frame-Options", "DENY");                         // pas d'inclusion dans une autre page
                // same-origin et non no-referrer : avec no-referrer, Chromium envoie « Origin: null » sur le formulaire
                // de connexion, que la protection CSRF refuse (connexion impossible dans un vrai navigateur).
                // same-origin ne transmet toujours rien aux autres sites.
                h.set("Referrer-Policy", "same-origin");
                h.set("Cross-Origin-Opener-Policy", "same-origin");
                h.set("Cross-Origin-Resource-Policy", "same-origin");
                h.set("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=()");
                t.traiter(ex);
            } catch (IOException e) {
                LOG.log(Level.FINE, "échange interrompu : " + ex.getRequestURI(), e);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "erreur sur " + ex.getRequestURI(), e);
                try {
                    repondreJson(ex, 500, Json.erreur("erreur interne"));
                } catch (IOException | RuntimeException ignoree) {
                    // en-têtes déjà envoyés ou client parti : rien de plus à faire
                }
            }
        };
    }

    /** Compte connecté et son rôle ; vide sans session ou si la connexion n'est pas exigée. */
    Optional<Authentification.Compte> compte(HttpExchange ex) {
        Authentification auth = authentification;
        return auth == null ? Optional.empty() : auth.compte(jetonSession(ex));
    }

    /** Identifiant du soignant connecté, ou « poste » si la connexion n'est pas exigée. */
    String utilisateur(HttpExchange ex) {
        Authentification auth = authentification;
        return auth == null ? "poste" : auth.session(jetonSession(ex)).orElse("inconnu");
    }

    static String jetonSession(HttpExchange ex) {
        for (String entete : ex.getRequestHeaders().getOrDefault("Cookie", List.of())) {
            for (String morceau : entete.split(";")) {
                String m = morceau.strip();
                if (m.startsWith(COOKIE_SESSION + "=")) return m.substring(COOKIE_SESSION.length() + 1);
            }
        }
        return null;
    }

    /**
     * Derrière un mandataire inverse (HTTPS public avec Let's Encrypt), toutes les requêtes viennent de son adresse :
     * le blocage par adresse après des échecs de connexion bloquerait tout le monde, et l'audit ne verrait qu'une IP.
     * Pour ces seules adresses, l'adresse du client est lue dans X-Forwarded-For (dernière entrée, ajoutée par le
     * mandataire lui-même ; les précédentes peuvent être forgées par le client).
     */
    String adresseClient(HttpExchange ex) {
        String directe = ex.getRemoteAddress().getAddress().getHostAddress();
        if (!proxysDeConfiance.contains(directe)) return directe;
        String transmise = ex.getRequestHeaders().getFirst("X-Forwarded-For");
        if (transmise == null || transmise.isBlank()) return directe;
        String derniere = transmise.substring(transmise.lastIndexOf(',') + 1).strip();
        return derniere.matches("[0-9A-Fa-f:.]{2,45}") ? derniere : directe;
    }

    /** Journal d'audit : une panne de la base ne doit pas empêcher l'action elle-même. */
    void noterAudit(HttpExchange ex, String qui, String action, String detail) {
        var t = traces;
        if (t == null) return;
        try {
            t.noter(new EntreeAudit(Instant.now(), qui, action, detail,
                    adresseClient(ex)));
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "journal d'audit indisponible : " + action + " " + detail + " par " + qui, e);
        }
    }
}
