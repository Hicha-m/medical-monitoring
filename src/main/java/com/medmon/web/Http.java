package com.medmon.web;

import com.sun.net.httpserver.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/**
 * Outils HTTP partagés par toutes les routes : lire une requête, contrôler sa méthode et son origine, répondre.
 * Aucun état : tout est statique.
 */
public final class Http {
    private Http() { }

    static final int TAILLE_MAX_FORMULAIRE = 4096;

    /** En dessous, gzip ne gagne presque rien (un paquet TCP) et coûte du CPU. */
    static final int TAILLE_MIN_COMPRESSION = 1400;

    /** N'accepte que GET et HEAD ; répond 405 sinon. */
    static boolean methodeLecture(HttpExchange ex) throws IOException {
        String m = ex.getRequestMethod();
        if (m.equals("GET") || m.equals("HEAD")) return true;
        ex.getResponseHeaders().set("Allow", "GET, HEAD");
        repondreTexte(ex, 405, "méthode non autorisée");
        return false;
    }

    /** Vrai pour un POST venu de nos pages (protection CSRF) ; sinon répond 405 ou 403 et renvoie faux. */
    static boolean actionAutorisee(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            ex.getResponseHeaders().set("Allow", "POST");
            repondreTexte(ex, 405, "méthode non autorisée");
            return false;
        }
        if (!origineAutorisee(ex) || ex.getRequestHeaders().getFirst("X-Medmon-Action") == null) {
            repondreJson(ex, 403, Json.erreur("requête refusée"));
            return false;
        }
        return true;
    }

    /** Refuse un formulaire posté depuis un autre site (en-tête Origin d'un autre hôte). */
    static boolean origineAutorisee(HttpExchange ex) {
        String origine = ex.getRequestHeaders().getFirst("Origin");
        String hote = ex.getRequestHeaders().getFirst("Host");
        if (origine == null || origine.equals("null")) return origine == null;
        return hote != null && origine.equals("https://" + hote);
    }

    /** Champs du formulaire envoyé en POST. */
    static Map<String, String> formulaire(HttpExchange ex) throws IOException {
        return parametres(new String(ex.getRequestBody().readNBytes(TAILLE_MAX_FORMULAIRE + 1), StandardCharsets.UTF_8));
    }

    static Map<String, String> parametres(String requete) {
        Map<String, String> p = new HashMap<>();
        if (requete == null || requete.isEmpty()) return p;
        for (String paire : requete.split("&")) {
            int i = paire.indexOf('=');
            String cle = i < 0 ? paire : paire.substring(0, i);
            String valeur = i < 0 ? "" : paire.substring(i + 1);
            try {
                p.putIfAbsent(URLDecoder.decode(cle, StandardCharsets.UTF_8),
                        URLDecoder.decode(valeur, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                // encodage % invalide : paramètre ignoré
            }
        }
        return p;
    }

    static void repondreJson(HttpExchange ex, int statut, String json) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        envoyer(ex, statut, compresserSiUtile(ex, json.getBytes(StandardCharsets.UTF_8)));
    }

    static void repondreTexte(HttpExchange ex, int statut, String texte) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        envoyer(ex, statut, texte.getBytes(StandardCharsets.UTF_8));
    }

    static void rediriger(HttpExchange ex, String destination) throws IOException {
        ex.getResponseHeaders().set("Location", destination);
        envoyer(ex, 303, new byte[0]);
    }

    static void envoyer(HttpExchange ex, int statut, byte[] corps) throws IOException {
        viderRequete(ex);
        if (ex.getRequestMethod().equals("HEAD")) {
            ex.sendResponseHeaders(statut, -1);
            return;
        }
        ex.sendResponseHeaders(statut, corps.length == 0 ? -1 : corps.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(corps);
        }
    }

    /**
     * Compresse en gzip si le navigateur l'accepte et que le corps est assez gros (P-03) : le JSON des mesures
     * se réduit d'un facteur 5 à 10, ce qui compte sur une liaison lente (4G, Wi-Fi d'hôpital, tunnel).
     */
    static byte[] compresserSiUtile(HttpExchange ex, byte[] corps) throws IOException {
        ex.getResponseHeaders().add("Vary", "Accept-Encoding");
        String accepte = ex.getRequestHeaders().getFirst("Accept-Encoding");
        if (corps.length < TAILLE_MIN_COMPRESSION || accepte == null || !accepte.toLowerCase(Locale.ROOT).contains("gzip")) {
            return corps;
        }
        ByteArrayOutputStream sortie = new ByteArrayOutputStream(corps.length / 4 + 64);
        try (GZIPOutputStream gz = new GZIPOutputStream(sortie)) {
            gz.write(corps);
        }
        ex.getResponseHeaders().set("Content-Encoding", "gzip");
        return sortie.toByteArray();
    }

    /**
     * À appeler avant de répondre. Un refus (401, 403...) part souvent sans que le corps du POST ait été lu : s'il arrive
     * après la réponse, la requête suivante de la même connexion peut rester sans réponse (vu 1 fois sur 16 dans RolesTest).
     */
    public static void viderRequete(HttpExchange ex) throws IOException {
        if (ex.getRequestBody().readNBytes(TAILLE_MAX_FORMULAIRE + 1).length > TAILLE_MAX_FORMULAIRE) {
            ex.getResponseHeaders().set("Connection", "close");   // trop long pour être lu : connexion abandonnée
        }
    }
}
