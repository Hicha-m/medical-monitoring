package com.medmon.web;

import com.medmon.securite.Droit;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static com.medmon.web.Http.compresserSiUtile;
import static com.medmon.web.Http.envoyer;
import static com.medmon.web.Http.methodeLecture;
import static com.medmon.web.Http.rediriger;
import static com.medmon.web.Http.repondreTexte;

/** Pages, styles et scripts du tableau de bord, lus dans le classpath {@code /web/} : {@code GET /} et ses fichiers. */
final class PagesStatiques {
    private final Acces acces;

    PagesStatiques(Acces acces) { this.acces = acces; }

    void installer(HttpsServer serveur) {
        serveur.createContext("/", acces.protege(null, this::statique));   // pages et scripts : aucune donnée
    }

    private static final String RACINE_STATIQUE = "/web/";

    /** Chemins statiques autorisés : segments simples, sans "..", sans antislash ni caractères exotiques. */
    private static final Pattern CHEMIN_SUR = Pattern.compile("(?:[A-Za-z0-9_-][A-Za-z0-9._-]*/)*[A-Za-z0-9_-][A-Za-z0-9._-]*");

    private static final Map<String, String> TYPES_CONTENU = Map.of(
            "html", "text/html; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "js", "text/javascript; charset=utf-8",
            "json", "application/json; charset=utf-8",
            "svg", "image/svg+xml",
            "png", "image/png",
            "webmanifest", "application/manifest+json",
            "ico", "image/x-icon",
            "woff2", "font/woff2",
            "txt", "text/plain; charset=utf-8");

    private void statique(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String chemin = ex.getRequestURI().getPath();   // déjà décodé : "%2e%2e" devient ".." et est refusé
        boolean admin = acces.compte(ex).filter(c -> c.peut(Droit.ADMINISTRER)).isPresent();
        if (chemin.equals("/admin.html") && !admin) {
            rediriger(ex, "/");
            return;
        }
        if (admin && (chemin.equals("/") || chemin.equals("/index.html"))) {
            rediriger(ex, "/admin.html");   // l'administrateur n'a pas accès aux patients
            return;
        }
        if (chemin.equals("/")) chemin = "/index.html";
        String relatif = chemin.substring(1);
        String extension = relatif.substring(relatif.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String typeContenu = TYPES_CONTENU.get(extension);
        if (!CHEMIN_SUR.matcher(relatif).matches() || relatif.contains("..") || typeContenu == null) {
            repondreTexte(ex, 404, "introuvable");
            return;
        }
        byte[] contenu;
        try (InputStream in = ServeurWeb.class.getResourceAsStream(RACINE_STATIQUE + relatif)) {
            if (in == null) {
                repondreTexte(ex, 404, "introuvable");
                return;
            }
            contenu = in.readAllBytes();
        }
        ex.getResponseHeaders().set("Content-Type", typeContenu);
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        // Empreinte du fichier (P-03) : à la visite suivante, le navigateur demande « a-t-il changé ? » et reçoit
        // 304 sans corps au lieu de retélécharger app.js et style.css. no-cache garde la vérification à chaque fois.
        String etag = "\"" + Integer.toHexString(Arrays.hashCode(contenu)) + "-" + contenu.length + "\"";
        ex.getResponseHeaders().set("ETag", etag);
        if (etag.equals(ex.getRequestHeaders().getFirst("If-None-Match"))) {
            ex.sendResponseHeaders(304, -1);
            ex.close();
            return;
        }
        if (!extension.equals("png") && !extension.equals("woff2")) contenu = compresserSiUtile(ex, contenu);
        if (extension.equals("html")) {
            ex.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'");
        }
        envoyer(ex, 200, contenu);
    }
}
