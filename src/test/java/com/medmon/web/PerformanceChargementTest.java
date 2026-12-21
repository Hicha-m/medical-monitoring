package com.medmon.web;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.MesureRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de performance du chemin « l'infirmière ouvre le tableau de bord » (docs/performances.md).
 * <p>
 * Chaque test mesure, écrit son résultat dans {@code target/performances/resultats.csv} et vérifie un budget
 * large (×3 à ×10 de la valeur mesurée sur le conteneur de développement, 4 cœurs) : il échoue si une
 * modification fait régresser l'ordre de grandeur, pas pour un écart de bruit.
 * Lancer seuls : {@code mvn test -Dtest='Performance*'}.
 */
@Tag("performance")
class PerformanceChargementTest {
    private static final char[] MDP = "secret-test".toCharArray();
    private static final int PATIENTS = 200;
    /** Le navigateur n'ouvre que 6 connexions HTTP/1.1 par serveur, dont une prise par le flux temps réel. */
    private static final int CONNEXIONS_NAVIGATEUR = 5;
    private static final TypeParametre[] TYPES = TypeParametre.values();

    @TempDir
    static Path dossier;
    private static ServeurWeb serveur;
    private static HttpClient client;
    private static FenetreRecente fenetre;
    private static final List<Mesure> dernieres = new ArrayList<>();
    private static final Path RESULTATS = Path.of("target", "performances", "resultats.csv");

    /** Dépôt indexé, quasi instantané : ce qu'on mesure est le coût du protocole, pas celui de la base. */
    static final class MesuresIndexees implements MesureRepository {
        final Map<String, List<Mesure>> parSerie = new ConcurrentHashMap<>();
        final AtomicLong requetes = new AtomicLong();

        @Override
        public void enregistrer(Mesure m) {
            parSerie.computeIfAbsent(m.patientId() + "|" + m.type(), k -> new ArrayList<>()).add(m);
        }

        @Override
        public List<Mesure> historique(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
            requetes.incrementAndGet();
            return parSerie.getOrDefault(patientId + "|" + type, List.of()).stream()
                    .filter(m -> !m.horodatage().isBefore(depuis) && !m.horodatage().isAfter(jusqua)).toList();
        }
    }

    private static MesuresIndexees depot;

    @BeforeAll
    static void demarrer() throws Exception {
        Path keystore = dossier.resolve("perf.p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12",
                "-keystore", keystore.toString(), "-storepass", new String(MDP), "-keypass", new String(MDP))
                .redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0);

        // Une minute de mesures pour 200 patients, aux fréquences du simulateur (FC, SpO2 1 Hz ; FR 4 s ; PA 30 s ; T° 60 s).
        depot = new MesuresIndexees();
        fenetre = new FenetreRecente(Duration.ofSeconds(120));
        Instant maintenant = Instant.now();
        for (int i = 0; i < PATIENTS; i++) {
            String patient = "P" + i, chambre = String.valueOf(100 + i), appareil = "APP-" + i;
            for (TypeParametre t : TYPES) {
                int periode = switch (t) {
                    case FREQUENCE_RESPIRATOIRE -> 4; case PRESSION_SYSTOLIQUE, PRESSION_DIASTOLIQUE -> 30;
                    case TEMPERATURE -> 60; default -> 1;
                };
                Mesure derniere = null;
                for (int s = 60; s >= 0; s -= periode) {
                    derniere = new Mesure(appareil, patient, chambre, t, 70 + (s % 7), maintenant.minusSeconds(s));
                    depot.enregistrer(derniere);
                    fenetre.ajouter(derniere);
                }
                dernieres.add(derniere);
            }
        }
        serveur = new ServeurWeb(0, ServeurWeb.chargerContexteSsl(keystore, MDP), depot, new DemoWeb.AlertesMemoire());
        serveur.definirDernieres(() -> dernieres);
        serveur.definirFenetre(fenetre);
        serveur.demarrer();

        KeyStore confiance = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) { confiance.load(in, MDP); }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(confiance);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, tmf.getTrustManagers(), null);
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(ssl).build();
        Files.createDirectories(RESULTATS.getParent());
        if (!Files.exists(RESULTATS)) Files.writeString(RESULTATS, "date,test,mesure,valeur,unite\n");
    }

    @AfterAll
    static void arreter() {
        if (serveur != null) serveur.close();
        if (client != null) client.close();
    }

    private static void noter(String test, String mesure, double valeur, String unite) throws Exception {
        Files.writeString(RESULTATS, String.format(java.util.Locale.ROOT, "%s,%s,%s,%.2f,%s%n",
                Instant.now(), test, mesure, valeur, unite), java.nio.file.StandardOpenOption.APPEND);
        System.out.printf("[perf] %s - %s = %.2f %s%n", test, mesure, valeur, unite);
    }

    private static HttpResponse<byte[]> get(String chemin, String... entetes) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("https://localhost:" + serveur.port() + chemin));
        for (int i = 0; i < entetes.length; i += 2) b.header(entetes[i], entetes[i + 1]);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    /** Ancien chargement : une requête par patient et par paramètre, 5 à la fois comme le navigateur. */
    private static long chargerCommeAvant(long latenceMs) throws Exception {
        Semaphore connexions = new Semaphore(CONNEXIONS_NAVIGATEUR);
        long t0 = System.nanoTime();
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < PATIENTS; i++) {
                for (TypeParametre t : TYPES) {
                    String chemin = "/api/historique?patient=P" + i + "&type=" + t + "&minutes=1";
                    ex.submit(() -> {
                        connexions.acquire();
                        try {
                            Thread.sleep(latenceMs);   // un aller-retour réseau par requête
                            assertEquals(200, get(chemin).statusCode());
                        } finally {
                            connexions.release();
                        }
                        return null;
                    });
                }
            }
        }
        return (System.nanoTime() - t0) / 1_000_000;
    }

    private static long chargerEnUneRequete(long latenceMs) throws Exception {
        long t0 = System.nanoTime();
        Thread.sleep(latenceMs);
        HttpResponse<byte[]> r = get("/api/recentes?secondes=70", "Accept-Encoding", "gzip");
        assertEquals(200, r.statusCode());
        return (System.nanoTime() - t0) / 1_000_000;
    }

    @Test
    void lesCourbesDeTousLesPatientsArriventEnUneRequete() throws Exception {
        chargerEnUneRequete(0);   // échauffement (JIT, connexion TLS)
        chargerCommeAvant(0);
        long requetesAvant = depot.requetes.get();
        long avant0 = chargerCommeAvant(0);
        long apres0 = chargerEnUneRequete(0);
        long avant40 = chargerCommeAvant(40);
        long apres40 = chargerEnUneRequete(40);
        noter("chargement-courbes", "avant (1200 requetes) latence 0", avant0, "ms");
        noter("chargement-courbes", "apres (1 requete) latence 0", apres0, "ms");
        noter("chargement-courbes", "avant (1200 requetes) latence 40 ms", avant40, "ms");
        noter("chargement-courbes", "apres (1 requete) latence 40 ms", apres40, "ms");
        assertEquals(2L * PATIENTS * TYPES.length, depot.requetes.get() - requetesAvant, "requêtes en base de l'ancien chargement");
        // 1 200 requêtes / 5 connexions × 40 ms ≥ 9,6 s : borne physique de l'ancien chargement.
        assertTrue(avant40 >= 9_000, "l'ancien chargement est borné par la file du navigateur : " + avant40 + " ms");
        assertTrue(apres40 < 1_000, "une requête, même à 40 ms d'aller-retour : " + apres40 + " ms");
        assertTrue(apres0 < 300, "construction et envoi de 200 patients : " + apres0 + " ms");
    }

    @Test
    void laReponseUniqueResteLegere() throws Exception {
        HttpResponse<byte[]> brute = get("/api/recentes?secondes=70");
        HttpResponse<byte[]> gz = get("/api/recentes?secondes=70", "Accept-Encoding", "gzip");
        assertEquals("gzip", gz.headers().firstValue("Content-Encoding").orElse(""));
        int points = fenetre.points();
        noter("taille-recentes", "octets bruts 200 patients", brute.body().length, "o");
        noter("taille-recentes", "octets gzip 200 patients", gz.body().length, "o");
        noter("taille-recentes", "octets par point (brut)", (double) brute.body().length / points, "o");
        // Même contenu en liste de mesures complètes (ancien format) :
        int ancien = 0;
        for (List<Mesure> serie : depot.parSerie.values()) ancien += Json.mesures(serie).length();
        noter("taille-recentes", "octets ancien format", ancien, "o");
        assertTrue(brute.body().length * 8L < ancien, "format compact au moins 8 fois plus petit que l'ancien");
        assertTrue(gz.body().length * 3L < brute.body().length, "gzip divise encore au moins par 3");
    }

    @Test
    void lesFichiersStatiquesNeSontPasRetelecharges() throws Exception {
        HttpResponse<byte[]> premier = get("/app.js", "Accept-Encoding", "gzip");
        String etag = premier.headers().firstValue("ETag").orElseThrow();
        HttpResponse<byte[]> second = get("/app.js", "If-None-Match", etag);
        assertEquals(304, second.statusCode());
        assertEquals(0, second.body().length);
        noter("statique", "app.js gzip", premier.body().length, "o");
    }

    @Test
    void laFenetreSuitLeDebitDe1000Patients() throws Exception {
        // 1 000 patients, 10 minutes de FC et SpO2 à 1 Hz : ce que le pipeline lui donne en régime établi.
        FenetreRecente f = new FenetreRecente(Duration.ofSeconds(120));
        Instant t = Instant.now();
        int n = 0;
        long t0 = System.nanoTime();
        for (int s = 0; s < 600; s++) {
            for (int i = 0; i < 1000; i++) {
                f.ajouter(new Mesure("A", "P" + i, "1", TypeParametre.FREQUENCE_CARDIAQUE, 70, t.plusSeconds(s)));
                f.ajouter(new Mesure("A", "P" + i, "1", TypeParametre.SATURATION_OXYGENE, 97, t.plusSeconds(s)));
                n += 2;
            }
        }
        double nsParMesure = (System.nanoTime() - t0) / (double) n;
        long j0 = System.nanoTime();
        String json = f.json(t.plusSeconds(600 - 70), null);
        double msJson = (System.nanoTime() - j0) / 1e6;
        noter("fenetre-recente", "ajout", nsParMesure, "ns/mesure");
        noter("fenetre-recente", "json 1000 patients 70 s", msJson, "ms");
        noter("fenetre-recente", "json 1000 patients 70 s", json.length(), "o");
        noter("fenetre-recente", "points gardes", f.points(), "points");
        assertEquals(2 * 1000 * 121, f.points(), "seuls 120 s sont gardés (bornes comprises)");
        assertTrue(nsParMesure < 5_000, "ajout : " + nsParMesure + " ns (budget 5 µs, 1000 patients = 2000/s)");
        assertTrue(msJson < 500, "JSON de 1000 patients : " + msJson + " ms");
    }

    @Test
    void diffusionTempsReelDe1000PatientsVers5Ecrans() throws Exception {
        try (DiffuseurSse d = new DiffuseurSse()) {
            AtomicLong octets = new AtomicLong();
            List<DiffuseurSse.Client> clients = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                clients.add(d.inscrire(new OutputStream() {
                    @Override public void write(int b) { octets.incrementAndGet(); }
                    @Override public void write(byte[] b, int o, int l) { octets.addAndGet(l); }
                }));
            }
            int n = 50_000;
            Instant t = Instant.now();
            List<Mesure> mesures = new ArrayList<>(n);
            long attendu = 0;
            for (int i = 0; i < n; i++) {
                Mesure m = new Mesure("A", "P" + (i % 1000), "1", TypeParametre.FREQUENCE_CARDIAQUE, 72, t);
                mesures.add(m);
                attendu += 5L * DiffuseurSse.evenement("mesure", Json.mesure(m)).getBytes(StandardCharsets.UTF_8).length;
            }
            long t0 = System.nanoTime();
            for (Mesure m : mesures) d.publierMesure(m);
            for (DiffuseurSse.Client c : clients) c.attendreVidage(10_000);
            double us = (System.nanoTime() - t0) / 1e3 / n;
            noter("diffusion-sse", "publication + ecriture 5 ecrans", us, "us/mesure");
            assertEquals(attendu, octets.get(), "chaque écran a tout reçu");
            assertTrue(us < 100, "1000 patients à 2 mesures/s = 2000 mesures/s, budget 100 µs chacune : " + us);
        }
    }

    @Test
    void lesLecturesDHistoriqueLaissentDesConnexionsPourLEcriture() throws Exception {
        // Dépôt lent (50 ms par lecture) qui compte les lectures simultanées : 60 requêtes arrivent ensemble,
        // comme derrière Cloudflare en HTTP/2. Il ne doit jamais y en avoir plus que la limite en base.
        java.util.concurrent.atomic.AtomicInteger enCours = new java.util.concurrent.atomic.AtomicInteger(), max = new java.util.concurrent.atomic.AtomicInteger();
        MesureRepository lent = new MesureRepository() {
            @Override public void enregistrer(Mesure m) { }
            @Override public List<Mesure> historique(String p, TypeParametre t, Instant d, Instant j) {
                max.accumulateAndGet(enCours.incrementAndGet(), Math::max);
                try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                enCours.decrementAndGet();
                return List.of();
            }
        };
        ServeurWeb s = new ServeurWeb(0, ServeurWeb.chargerContexteSsl(dossier.resolve("perf.p12"), MDP), lent, new DemoWeb.AlertesMemoire());
        s.definirLecturesBaseMax(4);
        s.demarrer();
        try (HttpClient h2 = HttpClient.newBuilder().sslContext(clientSsl()).build();
             ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<Integer>> codes = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                codes.add(ex.submit(() -> h2.send(HttpRequest.newBuilder(URI.create("https://localhost:" + s.port()
                        + "/api/historique?patient=P1&type=FREQUENCE_CARDIAQUE&minutes=1")).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode()));
            }
            for (var c : codes) assertEquals(200, c.get());
        } finally {
            s.close();
        }
        noter("lectures-base", "lectures simultanees max (limite 4)", max.get(), "lectures");
        assertTrue(max.get() <= 4, "lectures simultanées : " + max.get());
    }

    private static SSLContext clientSsl() throws Exception {
        KeyStore confiance = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(dossier.resolve("perf.p12"))) { confiance.load(in, MDP); }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(confiance);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, tmf.getTrustManagers(), null);
        return ssl;
    }
}
