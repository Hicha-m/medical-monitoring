package com.medmon.simulateur.regie;

import com.medmon.securite.Authentification;
import com.medmon.securite.MotsDePasse;
import com.medmon.web.ServeurWeb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Sécurité de la régie : connexion obligatoire, comptes séparés, commandes protégées contre le CSRF. */
class ServeurRegieTest {
    private static final char[] MDP = "secret-test".toCharArray();
    @TempDir Path dossier;
    private ServeurRegie regie;
    private HttpClient client;

    @BeforeEach
    void demarrer() throws Exception {
        Path ks = dossier.resolve("t.p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12",
                "-keystore", ks.toString(), "-storepass", new String(MDP), "-keypass", new String(MDP)).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0);
        var auth = new Authentification(Map.of("admin", MotsDePasse.hacher("bon-mot-de-passe".toCharArray())), Duration.ofHours(1));
        regie = new ServeurRegie(new InetSocketAddress("127.0.0.1", 0), ServeurWeb.chargerContexteSsl(ks, MDP),
                List.of(MoteurScenariosTest.appareil(1), MoteurScenariosTest.appareil(2)),
                new CatalogueScenarios(null), new JournalRegie(), auth);
        regie.demarrer();
        KeyStore confiance = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(ks)) { confiance.load(in, MDP); }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(confiance);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, tmf.getTrustManagers(), null);
        client = HttpClient.newBuilder().sslContext(ssl).build();
    }

    @AfterEach
    void arreter() {
        regie.close();
        client.close();
    }

    private URI uri(String chemin) { return URI.create("https://localhost:" + regie.port() + chemin); }

    private HttpResponse<String> get(String chemin, String cookie) throws Exception {
        var b = HttpRequest.newBuilder(uri(chemin));
        if (cookie != null) b.header("Cookie", cookie);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String chemin, String corps, String cookie, boolean enteteAction) throws Exception {
        var b = HttpRequest.newBuilder(uri(chemin)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(corps));
        if (cookie != null) b.header("Cookie", cookie);
        if (enteteAction) b.header("X-Medmon-Action", "1");
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String connecter(String mdp) throws Exception {
        var r = post("/api/connexion", "identifiant=admin&motdepasse=" + mdp, null, false);
        assertEquals(303, r.statusCode());
        return r.headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith(ServeurRegie.COOKIE + "="))
                .map(c -> c.split(";")[0]).findFirst().orElse(null);
    }

    @Test
    void sans_session_tout_est_refuse() throws Exception {
        assertEquals(303, get("/", null).statusCode(), "page : redirection vers la connexion");
        assertEquals(401, get("/api/etat", null).statusCode());
        assertEquals(401, post("/api/executer", "script=FC+0&cibles=tous", null, true).statusCode());
        assertEquals(200, get("/connexion.html", null).statusCode());
    }

    @Test
    void mauvais_mot_de_passe_refuse() throws Exception {
        assertNull(connecter("faux"));
    }

    @Test
    void un_cookie_de_soignant_n_ouvre_pas_la_regie() throws Exception {
        assertEquals(401, get("/api/etat", "__Host-medmon_session=nimporte").statusCode());
    }

    @Test
    void commande_avec_session_et_entete_executee_et_tracee() throws Exception {
        String c = connecter("bon-mot-de-passe");
        assertNotNull(c);
        var r = post("/api/executer", "script=FC+150&cibles=PAT-001", c, true);
        assertEquals(200, r.statusCode(), r.body());
        Thread.sleep(300);
        String etat = get("/api/etat", c).body();
        assertTrue(etat.contains("\"utilisateur\":\"admin\""));
        assertTrue(etat.contains("FC → 150"), "tracé au journal : " + etat);
    }

    @Test
    void commande_sans_entete_ou_d_un_autre_site_refusee() throws Exception {
        String c = connecter("bon-mot-de-passe");
        assertEquals(403, post("/api/executer", "script=FC+0&cibles=tous", c, false).statusCode(), "CSRF : en-tête manquant");
        var autreSite = client.send(HttpRequest.newBuilder(uri("/api/executer")).header("Cookie", c).header("X-Medmon-Action", "1")
                .header("Origin", "https://pirate.example").header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("script=FC+0&cibles=tous")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, autreSite.statusCode());
        assertEquals(405, get("/api/executer", c).statusCode());
    }

    @Test
    void erreurs_de_script_et_cibles_inconnues() throws Exception {
        String c = connecter("bon-mot-de-passe");
        var r = post("/api/executer", "script=XYZ+1&cibles=PAT-001", c, true);
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("ligne 1"));
        var inconnu = post("/api/executer", "script=FC+80&cibles=PAT-404", c, true);
        assertEquals(400, inconnu.statusCode());
        assertTrue(inconnu.body().contains("PAT-404"));
        var verif = post("/api/verifier", "script=0+FC+150+en+30s", c, true);
        assertTrue(verif.body().contains("\"ok\":true"), verif.body());
    }

    @Test
    void bibliotheque_servie() throws Exception {
        String c = connecter("bon-mot-de-passe");
        String corps = get("/api/scenarios", c).body();
        assertTrue(corps.contains("arret-cardiaque") && corps.contains("capteur-deplace"));
        assertEquals(404, get("/../config.properties", c).statusCode());
    }
}
