package com.medmon.web;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServeurWebTest {
    private static final char[] MOT_DE_PASSE = "secret-test".toCharArray();

    @TempDir
    Path dossier;

    private ServeurWeb serveur;
    private HttpClient client;
    private DemoWeb.AlertesMemoire alertes;
    private DemoWeb.MesuresMemoire mesures;

    @BeforeEach
    void demarrer() throws Exception {
        Path keystore = dossier.resolve("test.p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", keystore.toString(),
                "-storepass", new String(MOT_DE_PASSE), "-keypass", new String(MOT_DE_PASSE))
                .redirectErrorStream(true).start();
        String sortie = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0, "keytool : " + sortie);

        mesures = new DemoWeb.MesuresMemoire();
        alertes = new DemoWeb.AlertesMemoire();
        serveur = new ServeurWeb(0, ServeurWeb.chargerContexteSsl(keystore, MOT_DE_PASSE), mesures, alertes);
        serveur.demarrer();

        KeyStore confiance = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            confiance.load(in, MOT_DE_PASSE);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(confiance);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, tmf.getTrustManagers(), null);
        client = HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void arreter() {
        if (serveur != null) serveur.close();
        if (client != null) client.close();
    }

    private HttpResponse<String> get(String chemin) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(chemin)).timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String chemin) {
        return URI.create("https://localhost:" + serveur.port() + chemin);
    }

    @Test
    void sertLaPageDAccueil() throws Exception {
        HttpResponse<String> r = get("/");
        assertEquals(200, r.statusCode());
        assertEquals("text/html; charset=utf-8", r.headers().firstValue("Content-Type").orElseThrow());
        assertTrue(r.body().contains("<title>"));
        assertEquals("text/javascript; charset=utf-8",
                get("/app.js").headers().firstValue("Content-Type").orElseThrow());
        assertEquals("text/css; charset=utf-8",
                get("/style.css").headers().firstValue("Content-Type").orElseThrow());
    }

    @Test
    void refuseLaTraverseeDeRepertoire() throws Exception {
        assertEquals(404, get("/../config.properties").statusCode());
        assertEquals(404, get("/%2e%2e/config.properties").statusCode());
        assertEquals(404, get("/..%2fconfig.properties").statusCode());
        assertEquals(404, get("/inexistant.html").statusCode());
        assertEquals(404, get("/com/medmon/web/ServeurWeb.class").statusCode());
    }

    @Test
    void listeLesAlertesActives() throws Exception {
        HttpResponse<String> vide = get("/api/alertes/actives");
        assertEquals(200, vide.statusCode());
        assertEquals("application/json; charset=utf-8", vide.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("[]", vide.body());

        Alerte a = alertes.ouvrir(new Alerte(null, "PAT-001", "101", TypeParametre.FREQUENCE_CARDIAQUE,
                NiveauAlerte.HAUTE, 131, Instant.ofEpochMilli(1766080000000L), null));
        assertEquals("[" + Json.alerte(a) + "]", get("/api/alertes/actives").body());
    }

    @Test
    void renvoieLHistorique() throws Exception {
        Instant t = Instant.now().minusSeconds(30);
        Mesure m = new Mesure("APP-101", "PAT-001", "101", TypeParametre.FREQUENCE_CARDIAQUE, 75, t);
        mesures.enregistrer(m);
        mesures.enregistrer(new Mesure("APP-102", "PAT-002", "102", TypeParametre.FREQUENCE_CARDIAQUE, 90, t));
        HttpResponse<String> r = get("/api/historique?patient=PAT-001&type=FREQUENCE_CARDIAQUE&minutes=10");
        assertEquals(200, r.statusCode());
        assertEquals("[" + Json.mesure(m) + "]", r.body());
        assertEquals(400, get("/api/historique?patient=PAT-001&type=INCONNU").statusCode());
        assertEquals(400, get("/api/historique?type=FREQUENCE_CARDIAQUE").statusCode());
        assertEquals(400, get("/api/historique?patient=PAT-001&minutes=abc").statusCode());
    }

    @Test
    @Timeout(20)
    void diffuseLesEvenementsSse() throws Exception {
        HttpResponse<Stream<String>> r = client.send(HttpRequest.newBuilder(uri("/events")).build(),
                HttpResponse.BodyHandlers.ofLines());
        assertEquals(200, r.statusCode());
        assertEquals("text/event-stream; charset=utf-8", r.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("no-cache", r.headers().firstValue("Cache-Control").orElseThrow());
        while (serveur.diffuseur().nombreClients() == 0) Thread.sleep(10);

        Mesure m = new Mesure("APP-101", "PAT-001", "101", TypeParametre.FREQUENCE_CARDIAQUE, 72, Instant.now());
        serveur.diffuseur().publierMesure(m);
        Iterator<String> lignes = r.body().iterator();
        String ligne;
        do {
            ligne = lignes.next();
        } while (!ligne.startsWith("event:"));
        assertEquals("event: mesure", ligne);
        assertEquals("data: " + Json.mesure(m), lignes.next());
        assertEquals("", lignes.next());
        r.body().close();
    }

    // ------------------------------------------------------------ connexion des soignants

    private void exigerConnexion() {
        serveur.exigerConnexion(new com.medmon.securite.Authentification(
                java.util.Map.of("infirmier", com.medmon.securite.MotsDePasse.hacher("bon-mot-de-passe".toCharArray())),
                Duration.ofHours(12)));
    }

    private HttpResponse<String> poster(String chemin, String formulaire) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(chemin)).timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(formulaire)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getAvecCookie(String chemin, String cookie) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(chemin)).timeout(Duration.ofSeconds(10))
                .header("Cookie", cookie).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void sansConnexionLeTableauDeBordEtLesDonneesSontRefuses() throws Exception {
        exigerConnexion();
        HttpResponse<String> page = get("/");
        assertEquals(303, page.statusCode());
        assertEquals("/connexion.html", page.headers().firstValue("Location").orElseThrow());
        assertEquals(401, get("/api/alertes/actives").statusCode());
        assertEquals(401, get("/api/historique?patient=PAT-001").statusCode());
        assertEquals(401, get("/events").statusCode());
        assertEquals(200, get("/connexion.html").statusCode(), "la page de connexion reste accessible");
        // Le navigateur lit la fiche d'installation et ses icônes sans envoyer le cookie.
        assertEquals("application/manifest+json", get("/appli.webmanifest").headers().firstValue("Content-Type").orElseThrow());
        assertEquals("image/png", get("/icone-512.png").headers().firstValue("Content-Type").orElseThrow());
        assertEquals(200, get("/api/sante").statusCode(), "les compteurs ne contiennent aucune donnée patient");
    }

    @Test
    void connexionPuisAccesAuxDonnees() throws Exception {
        exigerConnexion();
        HttpResponse<String> refus = poster("/api/connexion", "identifiant=infirmier&motdepasse=faux");
        assertEquals(303, refus.statusCode());
        assertEquals("/connexion.html?erreur=identifiants", refus.headers().firstValue("Location").orElseThrow());
        assertTrue(refus.headers().firstValue("Set-Cookie").isEmpty());

        HttpResponse<String> ok = poster("/api/connexion", "identifiant=infirmier&motdepasse=bon-mot-de-passe");
        assertEquals(303, ok.statusCode());
        assertEquals("/", ok.headers().firstValue("Location").orElseThrow());
        String setCookie = ok.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(setCookie.contains("HttpOnly") && setCookie.contains("Secure") && setCookie.contains("SameSite=Strict"),
                setCookie);
        String cookie = setCookie.substring(0, setCookie.indexOf(';'));

        assertEquals(200, getAvecCookie("/api/alertes/actives", cookie).statusCode());
        assertEquals(200, getAvecCookie("/", cookie).statusCode());
        assertTrue(getAvecCookie("/api/session", cookie).body().contains("\"infirmier\""));

        HttpResponse<String> sortie = client.send(HttpRequest.newBuilder(uri("/api/deconnexion")).header("Cookie", cookie)
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(303, sortie.statusCode());
        assertEquals(401, getAvecCookie("/api/alertes/actives", cookie).statusCode(), "session fermée");
    }

    @Test
    void formulairePosteDepuisUnAutreSiteRefuse() throws Exception {
        exigerConnexion();
        HttpResponse<String> r = client.send(HttpRequest.newBuilder(uri("/api/connexion"))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Origin", "https://pirate.example")
                .POST(HttpRequest.BodyPublishers.ofString("identifiant=infirmier&motdepasse=bon-mot-de-passe")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, r.statusCode());
    }

    @Test
    void enTetesDeSecurite() throws Exception {
        var h = get("/").headers();
        assertTrue(h.firstValue("Strict-Transport-Security").isPresent());
        assertEquals("DENY", h.firstValue("X-Frame-Options").orElseThrow());
        assertTrue(h.firstValue("Content-Security-Policy").orElseThrow().contains("frame-ancestors 'none'"));
    }

    private HttpResponse<String> acquitter(long id, boolean avecEnTete) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri("/api/alertes/acquitter")).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("id=" + id));
        if (avecEnTete) b.header("X-Medmon-Action", "1");
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void acquittementPartageEtTrace() throws Exception {
        var traces = new com.medmon.persistance.memoire.MemoireTraces(alertes);
        serveur.definirTraces(traces);
        Alerte a = alertes.ouvrir(new Alerte(null, "PAT-001", "101", TypeParametre.FREQUENCE_CARDIAQUE,
                NiveauAlerte.HAUTE, 130, Instant.now(), null));

        assertEquals(403, acquitter(a.id(), false).statusCode(), "sans l'en-tête, refus (protection CSRF)");
        HttpResponse<String> r = acquitter(a.id(), true);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(409, acquitter(a.id(), true).statusCode(), "le premier acquittement fait foi");
        assertEquals(409, acquitter(999, true).statusCode(), "alerte inconnue");

        assertTrue(get("/api/acquittements").body().contains("\"alerteId\":" + a.id()));
        assertEquals("ACQUITTEMENT", traces.audit(10).get(0).action());
    }

    /** P-13 : sur 2 cœurs, 2 connexions muettes figeaient tout le programme quand les threads web étaient virtuels. */
    @Test
    @Timeout(60)
    void desConnexionsMuettesOuUnEcranFigeNeBloquentPersonne() throws Exception {
        assertEquals(200, get("/api/sante").statusCode());
        int n = 2 * Runtime.getRuntime().availableProcessors() + 2;
        java.util.List<java.net.Socket> ouvertes = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < n; i++) {   // poignée de main TLS faite, aucune requête (préconnexion d'un navigateur)
                var s = (javax.net.ssl.SSLSocket) client.sslContext().getSocketFactory().createSocket("localhost", serveur.port());
                ouvertes.add(s);
                s.startHandshake();
            }
            Thread.sleep(300);
            verifierToutRepond("connexions muettes");

            for (int i = 0; i < n; i++) {   // écrans figés : ils demandent le flux et ne le lisent jamais
                var s = (javax.net.ssl.SSLSocket) client.sslContext().getSocketFactory().createSocket("localhost", serveur.port());
                ouvertes.add(s);
                s.getOutputStream().write("GET /events HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes());
                assertEquals('H', s.getInputStream().read());
            }
            String gros = "\"" + "x".repeat(100_000) + "\"";
            for (int i = 0; i < 200; i++) serveur.diffuseur().publier("test", gros);   // 20 Mo : les tampons TCP débordent
            Thread.sleep(500);
            verifierToutRepond("écrans figés");
        } finally {
            for (java.net.Socket s : ouvertes) s.close();
        }
    }

    private void verifierToutRepond(String cas) throws Exception {
        var reponse = client.sendAsync(HttpRequest.newBuilder(uri("/api/sante")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reponse.get(5, TimeUnit.SECONDS).statusCode(), cas + " : les pages");
        var virtuel = new java.util.concurrent.CountDownLatch(1);   // les appareils sont servis par des threads virtuels
        Thread.ofVirtual().start(virtuel::countDown);
        assertTrue(virtuel.await(5, TimeUnit.SECONDS), cas + " : la réception des appareils");
    }
}
