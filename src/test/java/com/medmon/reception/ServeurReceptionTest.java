package com.medmon.reception;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.protocole.CodecMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class ServeurReceptionTest {
    private static final char[] MOT_DE_PASSE = "changeit".toCharArray();

    @TempDir
    static Path dossier;

    private static SSLContext contexteServeur;
    private static SSLContext contexteClient;

    private ServeurReception serveur;

    /** Keystore de test généré avec les mêmes options que scripts/generer-certificat.sh. */
    @BeforeAll
    static void genererCertificat() throws Exception {
        Path keystore = dossier.resolve("serveur.p12");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        Process p = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "medmon",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "365",
                "-dname", "CN=localhost, OU=Dev, O=MedMon, C=FR", "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", keystore.toString(),
                "-storepass", "changeit", "-keypass", "changeit")
                .redirectErrorStream(true).start();
        String sortie = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "keytool a échoué : " + sortie);
        contexteServeur = ContexteTls.serveur(keystore, MOT_DE_PASSE);
        contexteClient = ContexteTls.client(keystore, MOT_DE_PASSE);
    }

    @AfterEach
    void arreter() {
        if (serveur != null) serveur.close();
    }

    private ServeurReception demarrer(com.medmon.traitement.ConsommateurMesures consommateur) throws IOException {
        serveur = new ServeurReception(0, contexteServeur, consommateur);
        serveur.appliquerControles(ControlesMesures.AUCUN);   // ici on teste le transport, pas les contrôles
        serveur.demarrer();
        return serveur;
    }

    private SSLSocket connecter() throws IOException {
        SSLSocket s = (SSLSocket) contexteClient.getSocketFactory().createSocket("localhost", serveur.port());
        s.startHandshake();
        return s;
    }

    private static String ligne(String appareil, int i) {
        return CodecMessage.encoder(new Mesure(appareil, "PAT-" + appareil, "101",
                TypeParametre.FREQUENCE_CARDIAQUE, 60 + i % 40, Instant.now()));
    }

    private static void attendre(BooleanSupplier condition, String message) throws InterruptedException {
        long fin = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > fin) fail(message);
            Thread.sleep(20);
        }
    }

    @Test
    void plusieursAppareilsEnParallele() throws Exception {
        Queue<Mesure> recues = new ConcurrentLinkedQueue<>();
        demarrer(recues::add);

        int nbAppareils = 10;
        List<Future<?>> envois = new ArrayList<>();
        try (ExecutorService clients = Executors.newFixedThreadPool(nbAppareils)) {
            for (int a = 0; a < nbAppareils; a++) {
                String appareil = "APP-" + a;
                envois.add(clients.submit(() -> {
                    try (SSLSocket s = connecter();
                         Writer w = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8)) {
                        for (int i = 0; i < 50; i++) {
                            w.write(ligne(appareil, i) + "\n");
                            if (i == 25) w.write("MESURE|v1|ligne invalide\n");
                        }
                        w.flush();
                    }
                    return null;
                }));
            }
            for (Future<?> f : envois) f.get();
        }

        attendre(() -> serveur.mesuresRecues() == 500 && serveur.lignesRejetees() == 10
                        && serveur.connexionsActives() == 0,
                "reçues=" + serveur.mesuresRecues() + " rejetées=" + serveur.lignesRejetees());
        assertEquals(500, recues.size());
        assertEquals(500, serveur.mesuresRecues());
        assertEquals(10, serveur.lignesRejetees());
        for (int a = 0; a < nbAppareils; a++) {
            String appareil = "APP-" + a;
            assertEquals(50, recues.stream().filter(m -> m.appareilId().equals(appareil)).count());
        }
    }

    @Test
    void ligneTropLongueEtErreurDuConsommateurNeCoupentPasLaConnexion() throws Exception {
        Queue<Mesure> recues = new ConcurrentLinkedQueue<>();
        demarrer(m -> {
            if (m.appareilId().equals("APP-PANNE")) throw new IllegalStateException("panne simulée");
            recues.add(m);
        });
        try (SSLSocket s = connecter();
             Writer w = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8)) {
            w.write(ligne("APP-1", 1) + "\r\n");
            w.write("X".repeat(ServeurReception.TAILLE_MAX_LIGNE + 1) + "\n");
            w.write(ligne("APP-PANNE", 2) + "\n");
            w.write(ligne("APP-1", 3) + "\n");
            w.flush();
            attendre(() -> recues.size() == 2, "deux mesures attendues, reçues : " + recues.size());
            assertEquals(1, serveur.connexionsActives());
        }
        assertEquals(3, serveur.mesuresRecues());
        assertEquals(1, serveur.lignesRejetees());
    }

    @Test
    void closeFermeLesConnexionsOuvertes() throws Exception {
        demarrer(m -> {});
        try (SSLSocket s = connecter()) {
            attendre(() -> serveur.connexionsActives() == 1, "connexion non comptée");
            serveur.close();
            assertEquals(0, serveur.connexionsActives());
            // Fin de flux, ou alerte TLS si le serveur a fermé avant la fin de sa poignée de main (TLS 1.3) :
            // dans les deux cas la connexion est bien fermée par le serveur.
            try {
                assertEquals(-1, s.getInputStream().read(), "la connexion doit être fermée par le serveur");
            } catch (javax.net.ssl.SSLException fermeeEnCoursDeNegociation) {
                // attendu sous forte charge
            }
        }
    }

    @Test
    void lecteurLignesBorneLaTaille() throws Exception {
        String entree = "a".repeat(1024) + "\n" + "b".repeat(1025) + "\r\n" + "fin";
        var l = new ServeurReception.LecteurLignes(new java.io.StringReader(entree), 1024);
        assertEquals(1024, l.lire().length());
        assertFalse(l.derniereTropLongue());
        l.lire();
        assertTrue(l.derniereTropLongue());
        assertEquals("fin", l.lire());
        assertFalse(l.derniereTropLongue());
        assertNull(l.lire());
    }

    @Test
    void appareilMuetEstDeconnecteApresLeDelaiDInactivite() throws Exception {
        serveur = new ServeurReception(0, contexteServeur, m -> {},
                new ServeurReception.Reglages(1024, 100, 300, true));
        serveur.appliquerControles(ControlesMesures.AUCUN);   // ici on teste le transport, pas les contrôles
        serveur.demarrer();
        try (SSLSocket s = connecter()) {
            attendre(() -> serveur.connexionsActives() == 1, "connexion non comptée");
            attendre(() -> serveur.deconnexionsInactivite() == 1, "appareil muet non déconnecté");
            attendre(() -> serveur.connexionsActives() == 0, "connexion toujours comptée");
        }
    }

    @Test
    void refuseAuDelaDuNombreMaximalDeConnexions() throws Exception {
        serveur = new ServeurReception(0, contexteServeur, m -> {},
                new ServeurReception.Reglages(1024, 2, 0, true));
        serveur.appliquerControles(ControlesMesures.AUCUN);   // ici on teste le transport, pas les contrôles
        serveur.demarrer();
        try (SSLSocket a = connecter(); SSLSocket b = connecter()) {
            attendre(() -> serveur.connexionsActives() == 2, "connexions non comptées");
            try (SSLSocket c = (SSLSocket) contexteClient.getSocketFactory().createSocket("localhost", serveur.port())) {
                try {
                    c.startHandshake();
                    assertEquals(-1, c.getInputStream().read());
                } catch (IOException refusee) {
                    // attendu : le serveur a fermé la socket
                }
            }
            attendre(() -> serveur.connexionsRefusees() == 1, "connexion non refusée");
            assertEquals(2, serveur.connexionsActives());
        }
    }

    @Test
    void fonctionneAussiAvecDesThreadsSysteme() throws Exception {
        Queue<Mesure> recues = new ConcurrentLinkedQueue<>();
        serveur = new ServeurReception(0, contexteServeur, recues::add,
                new ServeurReception.Reglages(1024, 100, 0, false));
        serveur.appliquerControles(ControlesMesures.AUCUN);   // ici on teste le transport, pas les contrôles
        serveur.demarrer();
        try (SSLSocket s = connecter()) {
            Writer w = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8);
            w.write(ligne("APP-1", 1) + "\n");
            w.flush();
            attendre(() -> recues.size() == 1, "mesure non reçue");
        }
    }

    @Test
    void uneCourbeNEstPasUneMesureEtNePeutPasViserUnAutrePatient() throws Exception {
        Queue<Mesure> mesures = new ConcurrentLinkedQueue<>();
        Queue<com.medmon.modele.Onde> ondes = new ConcurrentLinkedQueue<>();
        serveur = new ServeurReception(0, contexteServeur, mesures::add);
        serveur.definirOndes(ondes::add);
        serveur.attaches().attacher("A", "PAT-A", "101");
        serveur.demarrer();
        Instant t = Instant.now();
        try (SSLSocket s = connecter(); Writer w = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8)) {
            w.write(onde("PAT-A", t) + "\n");
            w.write(onde("PAT-B", t) + "\n");                       // patient d'un autre moniteur
            w.write(onde("PAT-A", t.minusSeconds(600)) + "\n");     // horloge fausse
            w.write("ONDE|v1|A|PAT-A|101|ECG|8|x|AAAA\n");
            w.write(ligne("A", 0) + "\n");
            w.flush();
            attendre(() -> mesures.size() == 1, "la mesure passe après des courbes refusées");
        }
        assertEquals(1, ondes.size());
        assertEquals("PAT-A", ondes.peek().patientId());
        assertEquals(3, serveur.ondesRefusees());
        assertEquals(1, serveur.mesuresRecues(), "une courbe ne compte pas comme une mesure");
    }

    @Test
    void tropDeCourbesNeFaitPasJeterLesMesures() throws Exception {
        Queue<Mesure> mesures = new ConcurrentLinkedQueue<>();
        serveur = new ServeurReception(0, contexteServeur, mesures::add);
        serveur.definirOndes(o -> { });
        serveur.demarrer();
        try (SSLSocket s = connecter(); Writer w = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8)) {
            for (int i = 0; i < 500; i++) w.write(onde("PAT-A", Instant.now()) + "\n");
            for (int i = 0; i < 10; i++) w.write(ligne("A", i) + "\n");
            w.flush();
            attendre(() -> mesures.size() == 10, "mesures reçues : " + mesures.size());
        }
        assertTrue(serveur.ondesRefusees() > 300);
        assertEquals(0, serveur.mesuresLimitees());
    }

    private static String onde(String patient, Instant debut) {
        return com.medmon.protocole.CodecOnde.encoder(new com.medmon.modele.Onde("A", patient, "101", com.medmon.modele.TypeOnde.ECG,
                debut, 8, new byte[32]));
    }
}
