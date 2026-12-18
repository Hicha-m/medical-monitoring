package com.medmon.web;

import com.medmon.modele.TypeParametre;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Serveur HTTPS du tableau de bord (com.sun.net.httpserver, inclus dans le JDK).
 * <ul>
 *   <li>{@code GET /} et fichiers statiques du classpath {@code /web/}</li>
 *   <li>{@code GET /events} : flux SSE (mesures et alertes)</li>
 *   <li>{@code GET /api/alertes/actives} : alertes en cours (JSON)</li>
 *   <li>{@code GET /api/historique?patient=PAT-001&type=FREQUENCE_CARDIAQUE&minutes=10} : mesures (JSON)</li>
 * </ul>
 * Une requête = un thread virtuel : les connexions SSE, qui restent ouvertes, ne coûtent presque rien.
 */
public final class ServeurWeb implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ServeurWeb.class.getName());
    private static final String RACINE_STATIQUE = "/web/";
    private static final int MINUTES_MAX = 24 * 60;
    /** Chemins statiques autorisés : segments simples, sans "..", sans antislash ni caractères exotiques. */
    private static final Pattern CHEMIN_SUR = Pattern.compile("(?:[A-Za-z0-9_-][A-Za-z0-9._-]*/)*[A-Za-z0-9_-][A-Za-z0-9._-]*");
    private static final Map<String, String> TYPES_CONTENU = Map.of(
            "html", "text/html; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "js", "text/javascript; charset=utf-8",
            "json", "application/json; charset=utf-8",
            "svg", "image/svg+xml",
            "png", "image/png",
            "ico", "image/x-icon",
            "woff2", "font/woff2",
            "txt", "text/plain; charset=utf-8");

    private final HttpsServer serveur;
    private final ExecutorService executeur;
    private final DiffuseurSse diffuseur;
    private volatile java.util.function.Supplier<String> etatSante = () -> "{}";
    private final MesureRepository mesures;
    private final AlerteRepository alertes;
    private volatile boolean demarre;
    /** Seuils courants, fournis par le moteur d'alertes (vide tant qu'aucun n'est branché). */
    private volatile java.util.function.Supplier<Map<TypeParametre, com.medmon.modele.Seuil>> seuils = Map::of;

    public ServeurWeb(int port, SSLContext contexte, MesureRepository mesures, AlerteRepository alertes) {
        this(port, contexte, mesures, alertes, new DiffuseurSse());
    }

    public ServeurWeb(int port, SSLContext contexte, MesureRepository mesures, AlerteRepository alertes,
                      DiffuseurSse diffuseur) {
        this.diffuseur = Objects.requireNonNull(diffuseur, "diffuseur");
        this.mesures = Objects.requireNonNull(mesures, "mesures");
        this.alertes = Objects.requireNonNull(alertes, "alertes");
        try {
            serveur = HttpsServer.create(new InetSocketAddress(port), 0);
        } catch (IOException e) {
            throw new IllegalStateException("impossible d'ouvrir le port HTTPS " + port, e);
        }
        serveur.setHttpsConfigurator(new HttpsConfigurator(Objects.requireNonNull(contexte, "contexte")));
        executeur = Executors.newVirtualThreadPerTaskExecutor();
        serveur.setExecutor(executeur);
        serveur.createContext("/events", protege(this::evenements));
        serveur.createContext("/api/alertes/actives", protege(this::alertesActives));
        serveur.createContext("/api/historique", protege(this::historique));
        serveur.createContext("/api/sante", protege(this::sante));
        serveur.createContext("/api/alertes/recentes", protege(this::alertesRecentes));
        serveur.createContext("/api/seuils", protege(this::seuilsCourants));
        serveur.createContext("/", protege(this::statique));
    }

    /** Source du JSON renvoyé par /api/sante (compteurs de fonctionnement, pour la supervision et les bancs). */
    public void definirEtatSante(java.util.function.Supplier<String> source) {
        this.etatSante = Objects.requireNonNull(source, "source");
    }

    /** Branche la source des seuils affichés par le tableau de bord (ex. {@code moteur::seuils}). */
    public void definirSeuils(java.util.function.Supplier<Map<TypeParametre, com.medmon.modele.Seuil>> source) {
        this.seuils = Objects.requireNonNull(source, "source");
    }

    /** Diffuseur SSE à brancher sur le pipeline de traitement. */
    public DiffuseurSse diffuseur() {
        return diffuseur;
    }

    public void demarrer() {
        serveur.start();
        demarre = true;
        LOG.info(() -> "tableau de bord disponible sur https://localhost:" + port() + "/");
    }

    /** Port réellement écouté (utile avec le port 0). */
    public int port() {
        return serveur.getAddress().getPort();
    }

    @Override
    public void close() {
        diffuseur.close();          // libère d'abord les requêtes SSE en attente
        if (demarre) serveur.stop(0);
        executeur.shutdownNow();
    }

    /** Charge un SSLContext serveur depuis un keystore PKCS12 (délègue à {@link com.medmon.reception.ContexteTls}). */
    public static SSLContext chargerContexteSsl(Path keystore, char[] motDePasse) {
        return com.medmon.reception.ContexteTls.serveur(keystore, motDePasse);
    }

    // ---------------------------------------------------------------- routes

    private void evenements(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        if (ex.getRequestMethod().equals("HEAD")) {
            ex.sendResponseHeaders(200, -1);
            return;
        }
        ex.sendResponseHeaders(200, 0);
        OutputStream sortie = ex.getResponseBody();
        // Délai de reconnexion conseillé au navigateur, et premier octet pour déclencher "open".
        sortie.write("retry: 3000\n: connecté\n\n".getBytes(StandardCharsets.UTF_8));
        sortie.flush();
        DiffuseurSse.Client client = diffuseur.inscrire(sortie);
        if (client == null) {   // trop de navigateurs connectés (sse.clientsMax)
            ex.close();
            return;
        }
        try {
            client.attendreFin();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            diffuseur.retirer(client);
            ex.close();
        }
    }

    private void alertesActives(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, Json.alertes(alertes.actives()));
    }

    private void sante(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, etatSante.get());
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
        repondreJson(ex, 200, Json.alertes(alertes.recentes(Instant.now().minus(Duration.ofHours(heures)))));
    }

    private void seuilsCourants(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, Json.seuils(seuils.get()));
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
        repondreJson(ex, 200, Json.mesures(
                mesures.historique(patient, type, maintenant.minus(Duration.ofMinutes(minutes)), maintenant)));
    }

    private void statique(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String chemin = ex.getRequestURI().getPath();   // déjà décodé : "%2e%2e" devient ".." et est refusé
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
        if (extension.equals("html")) {
            ex.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; connect-src 'self'");
        }
        envoyer(ex, 200, contenu);
    }

    // ---------------------------------------------------------------- utilitaires HTTP

    @FunctionalInterface
    private interface Traitement {
        void traiter(HttpExchange ex) throws IOException;
    }

    /** Journalise les erreurs et garantit la fermeture de l'échange. */
    private static HttpHandler protege(Traitement t) {
        return ex -> {
            try (ex) {
                ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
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

    /** N'accepte que GET et HEAD ; répond 405 sinon. */
    private static boolean methodeLecture(HttpExchange ex) throws IOException {
        String m = ex.getRequestMethod();
        if (m.equals("GET") || m.equals("HEAD")) return true;
        ex.getResponseHeaders().set("Allow", "GET, HEAD");
        repondreTexte(ex, 405, "méthode non autorisée");
        return false;
    }

    private static void repondreJson(HttpExchange ex, int statut, String json) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        envoyer(ex, statut, json.getBytes(StandardCharsets.UTF_8));
    }

    private static void repondreTexte(HttpExchange ex, int statut, String texte) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        envoyer(ex, statut, texte.getBytes(StandardCharsets.UTF_8));
    }

    private static void envoyer(HttpExchange ex, int statut, byte[] corps) throws IOException {
        if (ex.getRequestMethod().equals("HEAD")) {
            ex.sendResponseHeaders(statut, -1);
            return;
        }
        ex.sendResponseHeaders(statut, corps.length == 0 ? -1 : corps.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(corps);
        }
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
}
