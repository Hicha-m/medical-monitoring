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
}
