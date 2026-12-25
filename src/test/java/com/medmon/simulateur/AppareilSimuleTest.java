package com.medmon.simulateur;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.protocole.CodecMessage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Envoi réel en TLS : un SSLServerSocket local (port 0) reçoit les lignes d'un appareil simulé.
 * Le certificat de test est généré avec keytool dans un répertoire temporaire, comme le fait
 * scripts/generer-certificat.sh.
 */
@Timeout(30)
class AppareilSimuleTest {
    private static final char[] MOT_DE_PASSE = "changeit".toCharArray();

    @TempDir
    static Path repertoire;
    static Path magasin;

    @BeforeAll
    static void genererCertificat() throws Exception {
        magasin = repertoire.resolve("test.p12");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        Process p = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "medmon",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "1",
                "-dname", "CN=localhost, OU=Test, O=MedMon, C=FR", "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", magasin.toString(),
                "-storepass", "changeit", "-keypass", "changeit")
                .redirectErrorStream(true).start();
        String sortie = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "keytool : " + sortie);
    }

    private static SSLServerSocket serveur() throws Exception {
        return serveur(0);
    }

    private static SSLServerSocket serveur(int port) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(magasin)) {
            ks.load(in, MOT_DE_PASSE);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, MOT_DE_PASSE);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(port);
    }

    private static AppareilSimule appareil(int port) throws Exception {
        SSLContext client = Simulateur.contexteSsl(magasin, MOT_DE_PASSE);
        return new AppareilSimule("APP-101", "PAT-001", "101",
                new GenerateurFrequenceCardiaque(new Random(1), 0.02), client.getSocketFactory(),
                "localhost", port, Duration.ofMillis(20), Duration.ofMillis(100));
    }

    private static List<Mesure> lire(SSLSocket connexion, int nombre) throws Exception {
        BufferedReader lecteur = new BufferedReader(
                new InputStreamReader(connexion.getInputStream(), StandardCharsets.UTF_8));
        Mesure[] mesures = new Mesure[nombre];
        for (int i = 0; i < nombre; i++) {
            String ligne = lecteur.readLine();
            assertNotNull(ligne, "connexion fermée trop tôt");
            mesures[i] = CodecMessage.decoder(ligne);
        }
        return List.of(mesures);
    }

    @Test
    void envoieDesLignesDecodablesSurUneConnexionPersistante() throws Exception {
        try (SSLServerSocket serveur = serveur()) {
            AppareilSimule a = appareil(serveur.getLocalPort());
            Thread t = Thread.ofVirtual().start(a);
            try (SSLSocket connexion = (SSLSocket) serveur.accept()) {
                for (Mesure m : lire(connexion, 5)) {
                    assertEquals("APP-101", m.appareilId());
                    assertEquals("PAT-001", m.patientId());
                    assertEquals("101", m.chambre());
                    assertEquals(TypeParametre.FREQUENCE_CARDIAQUE, m.type());
                    assertTrue(m.valeur() >= 30 && m.valeur() <= 200);
                }
            } finally {
                a.arreter();
                t.join();
            }
        }
    }

    @Test
    void seReconnecteApresUneCoupure() throws Exception {
        try (SSLServerSocket serveur = serveur()) {
            AppareilSimule a = appareil(serveur.getLocalPort());
            Thread t = Thread.ofVirtual().start(a);
            try {
                try (SSLSocket premiere = (SSLSocket) serveur.accept()) {
                    lire(premiere, 2);
                } // le serveur coupe la connexion
                try (SSLSocket seconde = (SSLSocket) serveur.accept()) {
                    assertEquals("APP-101", lire(seconde, 2).get(0).appareilId());
                }
            } finally {
                a.arreter();
                t.join();
            }
        }
    }

    /** Le numéro continue pendant la coupure (mesures manquées) ; un moniteur rallumé repart de 1. */
    @Test
    void numeroteAussiLesMesuresManqueesPendantUneCoupure() throws Exception {
        try (SSLServerSocket serveur = serveur()) {
            AppareilSimule a = appareil(serveur.getLocalPort());   // une mesure toutes les 20 ms
            Thread t = Thread.ofVirtual().start(a);
            com.medmon.protocole.NumeroMessage dernier = null;
            try {
                try (SSLSocket premiere = (SSLSocket) serveur.accept()) {
                    var lecteur = new BufferedReader(new InputStreamReader(premiere.getInputStream(), StandardCharsets.UTF_8));
                    dernier = CodecMessage.decoderMessage(lecteur.readLine()).numero();
                    for (int i = 0; i < 5; i++) {
                        var suivant = CodecMessage.decoderMessage(lecteur.readLine()).numero();
                        assertEquals(dernier.plus(1), suivant);
                        dernier = suivant;
                    }
                    a.couperReseau(Duration.ofMillis(1000));
                    for (String ligne; (ligne = lecteur.readLine()) != null; ) dernier = CodecMessage.decoderMessage(ligne).numero();
                } catch (java.io.IOException coupee) { /* la coupure peut arriver au milieu d'une lecture */ }
                try (SSLSocket seconde = (SSLSocket) serveur.accept()) {
                    var lecteur = new BufferedReader(new InputStreamReader(seconde.getInputStream(), StandardCharsets.UTF_8));
                    var reprise = CodecMessage.decoderMessage(lecteur.readLine()).numero();
                    assertEquals(dernier.demarrage(), reprise.demarrage(), "même allumage");
                    long perdues = reprise.ecartDepuis(dernier) - 1;
                    assertTrue(perdues >= 45 && perdues <= 150, "au moins 1 s à 50 mesures/s : " + perdues);
                    assertEquals(reprise.plus(1), CodecMessage.decoderMessage(lecteur.readLine()).numero());
                }
            } finally {
                a.arreter();
                t.join();
            }
        }
    }

    @Test
    void attendQueLeServeurSoitLance() throws Exception {
        int port;
        try (SSLServerSocket provisoire = serveur()) {
            port = provisoire.getLocalPort(); // port libre, mais personne n'écoute encore
        }
        AppareilSimule a = appareil(port);
        Thread t = Thread.ofVirtual().start(a);
        try {
            Thread.sleep(300); // quelques tentatives échouent
            try (SSLServerSocket serveur = serveur(port);
                 SSLSocket connexion = (SSLSocket) serveur.accept()) {
                assertEquals("APP-101", lire(connexion, 1).get(0).appareilId());
            }
        } finally {
            a.arreter();
            t.join();
        }
    }

    @Test
    void moniteurMultiparametreEnvoieChaqueParametreASaFrequence() throws Exception {
        try (SSLServerSocket serveur = serveur()) {
            Random r = new Random(5);
            GenerateurVital pas = new GenerateurVital(GenerateurVital.SYSTOLIQUE, r, 0);
            AppareilSimule a = new AppareilSimule("APP-101", "PAT-001", "101", List.of(
                    new AppareilSimule.Voie(new GenerateurFrequenceCardiaque(r, 0), Duration.ofMillis(20)),
                    new AppareilSimule.Voie(pas, Duration.ofMillis(200)),
                    new AppareilSimule.Voie(new GenerateurDiastolique(pas, r), Duration.ofMillis(200))),
                    Simulateur.contexteSsl(magasin, MOT_DE_PASSE).getSocketFactory(), "localhost",
                    serveur.getLocalPort(), Duration.ofMillis(100));
            Thread t = Thread.ofVirtual().start(a);
            try (SSLSocket connexion = (SSLSocket) serveur.accept()) {
                List<Mesure> m = lire(connexion, 33);
                long fc = m.stream().filter(x -> x.type() == TypeParametre.FREQUENCE_CARDIAQUE).count();
                long pa = m.stream().filter(x -> x.type() == TypeParametre.PRESSION_SYSTOLIQUE).count();
                assertTrue(fc >= 25 && pa >= 2 && pa <= 4, "FC " + fc + ", PAS " + pa + " : périodes respectées");
                for (int i = 0; i < m.size() - 1; i++) {
                    if (m.get(i).type() == TypeParametre.PRESSION_SYSTOLIQUE) {
                        Mesure d = m.get(i + 1);
                        assertEquals(TypeParametre.PRESSION_DIASTOLIQUE, d.type(), "diastolique juste après");
                        assertEquals(m.get(i).horodatage(), d.horodatage(), "même instant de mesure");
                    }
                }
            } finally {
                a.arreter();
                t.join();
            }
        }
    }

    @Test
    void lesCourbesSeSuiventSansTrouEtSArretentAvecLeurCapteur() throws Exception {
        try (SSLServerSocket serveur = serveur()) {
            AppareilSimule a = appareil(serveur.getLocalPort());   // FC seule : ECG sans onde de pouls
            a.activerOndes(Duration.ofMillis(64), new Random(2));
            Thread t = Thread.ofVirtual().start(a);
            try (SSLSocket connexion = (SSLSocket) serveur.accept();
                 BufferedReader lignes = new BufferedReader(new InputStreamReader(connexion.getInputStream(), StandardCharsets.UTF_8))) {
                List<com.medmon.modele.Onde> ondes = new java.util.ArrayList<>();
                int mesures = 0;
                while (ondes.size() < 20) {
                    String l = lignes.readLine();
                    if (com.medmon.protocole.CodecOnde.estOnde(l)) ondes.add(com.medmon.protocole.CodecOnde.decoder(l));
                    else mesures++;
                }
                for (int i = 0; i < ondes.size(); i++) {
                    var o = ondes.get(i);
                    assertEquals(com.medmon.modele.TypeOnde.ECG, o.type(), "pas d'oxymètre, pas d'onde de pouls");
                    assertEquals(8, o.echantillons().length);
                    if (i == 0) continue;
                    long trou = Duration.between(ondes.get(i - 1).debut(), o.debut()).toMillis() - 64;
                    assertTrue(Math.abs(trou) <= 8, "écart de " + trou + " ms entre deux morceaux");
                }
                assertTrue(a.mesuresEnvoyees() >= mesures && a.mesuresEnvoyees() < mesures + 10, "les courbes ne sont pas des mesures");

                a.couper(TypeParametre.FREQUENCE_CARDIAQUE, true);
                Thread.sleep(100);
                a.injecter("REPERE");
                while (!lignes.readLine().equals("REPERE")) { /* déjà en route */ }
                Thread.sleep(200);
                a.injecter("FIN");
                assertEquals("FIN", lignes.readLine(), "électrodes débranchées : plus de courbe");
            } finally {
                a.arreter();
                t.join();
            }
        }
    }
}
