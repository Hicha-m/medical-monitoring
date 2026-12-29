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
    private SSLContext tls;

    private ServeurRegie nouvelle(List<com.medmon.simulateur.AppareilSimule> appareils) {
        var auth = new Authentification(Map.of("admin", MotsDePasse.hacher("bon-mot-de-passe".toCharArray())), Duration.ofHours(1));
        return new ServeurRegie(new InetSocketAddress("127.0.0.1", 0), tls, appareils,
                new CatalogueScenarios(null), new JournalRegie(), auth);
    }

    @BeforeEach
    void demarrer() throws Exception {
        Path ks = dossier.resolve("t.p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12",
                "-keystore", ks.toString(), "-storepass", new String(MDP), "-keypass", new String(MDP)).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0);
        tls = ServeurWeb.chargerContexteSsl(ks, MDP);
        regie = nouvelle(List.of(MoteurScenariosTest.appareil(1), MoteurScenariosTest.appareil(2)));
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
        assertEquals("application/manifest+json", get("/appli.webmanifest", null).headers().firstValue("Content-Type").orElseThrow());
        assertEquals("image/png", get("/icone-512.png", null).headers().firstValue("Content-Type").orElseThrow());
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

    @Test
    void seuils_du_patient_et_alertes_spontanees() throws Exception {
        String c = connecter("bon-mot-de-passe");
        // Une unité entière : au moins un patient BPCO, dont la SpO2 normale descend à 88 %.
        var fc = com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE;
        var spo2 = com.medmon.modele.TypeParametre.SATURATION_OXYGENE;
        var periodes = Map.of(fc, Duration.ofSeconds(1), spo2, Duration.ofSeconds(1));
        var lits = new java.util.ArrayList<com.medmon.simulateur.AppareilSimule>();
        for (int i = 101; i <= 160; i++) {
            lits.add(new com.medmon.simulateur.AppareilSimule("APP-" + i, "", String.valueOf(i),
                    new com.medmon.simulateur.PhysiologiePatient(com.medmon.patients.Pathologie.AUTRE, periodes,
                            new java.util.Random(i), 0).voies(), null, "localhost", 1, Duration.ofSeconds(1)));
        }
        var h = new com.medmon.simulateur.HopitalSimule(new com.medmon.simulateur.HopitalSimule.Reglages(0, 0, 2027, 1, 1,
                Duration.ofMinutes(60), Duration.ofMinutes(180), 0, 0.005), lits, periodes, java.time.Clock.systemUTC());
        h.relierSih(l -> { });
        for (var a : lits) h.admettreMaintenant(a.appareilId());
        var defaut = Map.of(fc, new com.medmon.modele.Seuil(fc, 60, 100, 40, 131),
                spo2, new com.medmon.modele.Seuil(spo2, 95, 100, 91, Double.NaN));
        var bpco = lits.stream().filter(a -> h.sejourDe(a.appareilId()).orElseThrow().pathologieConnue()
                == com.medmon.patients.Pathologie.BPCO).findFirst().orElseThrow();
        regie.close();
        regie = nouvelle(List.of(bpco));
        regie.relierHopital(h);
        regie.definirSeuils(defaut);
        regie.demarrer();
        c = connecter("bon-mot-de-passe");
        String etat = get("/api/etat", c).body();
        var attendu = com.medmon.patients.Pathologie.BPCO.seuils(defaut).get(spo2);
        assertNotEquals(95, attendu.min());
        assertTrue(etat.contains("\"seuil\":{\"min\":" + com.medmon.web.Json.nombre(attendu.min())), etat);
        assertTrue(etat.contains("\"adapte\":true") && etat.contains("\"anomalies\":0.005"), etat);

        assertEquals(200, post("/api/anomalies", "probabilite=0.0002", c, true).statusCode());
        assertEquals(0.0002, h.probabiliteAnomalie());
        assertEquals(400, post("/api/anomalies", "probabilite=2", c, true).statusCode());
        assertEquals(400, post("/api/anomalies", "probabilite=abc", c, true).statusCode());
        assertEquals(403, post("/api/anomalies", "probabilite=0", c, false).statusCode(), "CSRF");
        assertEquals(0.0002, h.probabiliteAnomalie());
    }
}
