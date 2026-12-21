package com.medmon.reception;

import com.medmon.modele.Mesure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TLS mutuel entre les appareils et le serveur de réception, avec les certificats produits par
 * scripts/generer-certificat.sh (exécuté dans un dossier temporaire).
 */
class TlsMutuelTest {
    private static final char[] MDP = "changeit".toCharArray();

    @TempDir
    static Path certs;

    private final List<Mesure> recues = new CopyOnWriteArrayList<>();
    private ServeurReception serveur;

    @BeforeAll
    static void genererCertificats() throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "scripts/generer-certificat.sh", "2").redirectErrorStream(true);
        pb.environment().put("MEDMON_CERTS_DIR", certs.toString());
        pb.environment().put("PATH", Path.of(System.getProperty("java.home"), "bin") + ":" + System.getenv("PATH"));
        Process p = pb.start();
        String sortie = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(120, TimeUnit.SECONDS) && p.exitValue() == 0, "script : " + sortie);
    }

    @AfterEach
    void arreter() {
        if (serveur != null) serveur.close();
    }

    private void demarrer(boolean verifierIdentite) throws IOException {
        demarrer(verifierIdentite, ControlesMesures.PAR_DEFAUT);
    }

    private void demarrer(boolean verifierIdentite, ControlesMesures controles) throws IOException {
        SSLContext ctx = ContexteTls.serveur(certs.resolve("serveur.p12"), MDP, certs.resolve("autorite.p12"), MDP);
        serveur = new ServeurReception(0, ctx, recues::add);
        serveur.exigerCertificatClient(verifierIdentite);
        serveur.appliquerControles(controles);
        serveur.demarrer();
    }

    private SSLSocket connecter(String certificatAppareil) throws IOException {
        Path cle = certificatAppareil == null ? null : certs.resolve("appareils").resolve(certificatAppareil + ".p12");
        SSLContext ctx = ContexteTls.client(certs.resolve("autorite.p12"), MDP, cle, MDP);
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("localhost", serveur.port());
        s.startHandshake();
        return s;
    }

    private static void envoyer(SSLSocket s, String appareilId) throws IOException {
        OutputStream out = s.getOutputStream();
        out.write(("MESURE|v1|" + appareilId + "|PAT-001|101|FREQUENCE_CARDIAQUE|72.00|" + System.currentTimeMillis() + "\n")
                .getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private void attendre(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < fin) Thread.sleep(20);
    }

    @Test
    void appareilAvecSonCertificatEstAccepte() throws Exception {
        demarrer(true);
        try (SSLSocket s = connecter("APP-101")) {
            assertEquals("TLSv1.3", s.getSession().getProtocol());
            envoyer(s, "APP-101");
            attendre(() -> recues.size() == 1);
        }
        assertEquals(1, recues.size());
    }

    @Test
    void clientSansCertificatEstRefuse() throws Exception {
        demarrer(true);
        try (SSLSocket s = connecter(null)) {
            envoyer(s, "APP-101");
            // Selon la version de TLS, le refus arrive au handshake ou à la première lecture.
            assertThrows(IOException.class, () -> { for (int i = 0; i < 50; i++) { envoyer(s, "APP-101"); Thread.sleep(20); } });
        } catch (IOException attendue) {
            // refus pendant la négociation : c'est le comportement voulu
        }
        assertTrue(recues.isEmpty(), "aucune mesure ne doit être acceptée sans certificat");
    }

    @Test
    void appareilRevoqueEstRefuseMalgreSonCertificatValide() throws Exception {
        demarrer(true, new ControlesMesures(5_000, 30_000, 20, true, java.util.Set.of("APP-101")));
        try (SSLSocket s = connecter("APP-101")) {
            for (int i = 0; i < 50; i++) { envoyer(s, "APP-101"); Thread.sleep(20); }
        } catch (IOException attendue) {
            // le serveur a fermé la connexion : c'est le comportement voulu
        }
        attendre(() -> serveur.appareilsRevoquesRefuses() == 1);
        assertTrue(recues.isEmpty(), "un appareil révoqué ne doit rien pouvoir envoyer");
        assertEquals(1, serveur.appareilsRevoquesRefuses());
    }

    @Test
    void appareilQuiSeFaitPasserPourUnAutreEstRejete() throws Exception {
        demarrer(true);
        try (SSLSocket s = connecter("APP-101")) {
            envoyer(s, "APP-102");
            envoyer(s, "APP-101");
            attendre(() -> recues.size() == 1);
        }
        assertEquals(1, recues.size());
        assertEquals("APP-101", recues.get(0).appareilId());
        assertEquals(1, serveur.usurpationsRefusees());
    }

    @Test
    void certificatCommunAccepteQuandLIdentiteNEstPasVerifiee() throws Exception {
        demarrer(false);
        try (SSLSocket s = connecter("commun")) {
            envoyer(s, "APP-150");
            attendre(() -> recues.size() == 1);
        }
        assertEquals(1, recues.size());
    }

    @Test
    void seulLeCertificatDuSihPeutAdmettreOuFaireSortir() throws Exception {
        List<com.medmon.patients.CodecAdmission.Message> sih = new CopyOnWriteArrayList<>();
        demarrer(true);
        serveur.accepterAdmissions(sih::add, java.util.Set.of("SIH"));
        String sortie = com.medmon.patients.CodecAdmission.sortie("S-1", com.medmon.patients.MotifSortie.DECES,
                java.time.Instant.parse("2027-01-07T08:00:00Z")) + "\n";
        // Un moniteur (même authentique) ne peut pas déclarer la sortie ou le décès d'un patient.
        try (SSLSocket s = connecter("APP-101")) {
            s.getOutputStream().write(sortie.getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().flush();
            envoyer(s, "APP-101");
            attendre(() -> recues.size() == 1);
        } catch (IOException fermee) {
            // le serveur peut couper la connexion : c'est permis
        }
        attendre(() -> serveur.messagesSihRefuses() == 1);
        assertEquals(1, serveur.messagesSihRefuses());
        assertTrue(sih.isEmpty());

        try (SSLSocket s = connecter("SIH")) {
            s.getOutputStream().write(sortie.getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().flush();
            attendre(() -> sih.size() == 1);
        }
        assertEquals(1, sih.size());
        assertEquals(1, serveur.messagesSih());
    }

    @Test
    void revocationEnMarcheCoupeLaConnexionPuisRefuseLAppareil() throws Exception {
        var depot = new com.medmon.persistance.memoire.MemoireRevocations();
        var registre = new RegistreRevocations(depot);
        demarrer(true);
        serveur.definirRevocations(registre);
        String serie;
        try (SSLSocket s = connecter("APP-101"); SSLSocket voisin = connecter("APP-102")) {
            envoyer(s, "APP-101");
            attendre(() -> recues.size() == 1 && serveur.liaisons().size() == 2);
            var liaison = serveur.liaisons().get(0);
            assertEquals("APP-101", liaison.appareilId());
            assertTrue(liaison.expiration().isAfter(java.time.Instant.now()));
            serie = liaison.serie();

            long debut = System.nanoTime();
            assertTrue(registre.revoquer(new com.medmon.modele.Revocation("APP-101", serie, "volé", "admin", java.time.Instant.now())));
            attendre(() -> serveur.liaisons().size() == 1);
            assertEquals("APP-102", serveur.liaisons().get(0).appareilId(), "le voisin reste connecté");
            assertTrue(System.nanoTime() - debut < 1_000_000_000L, "coupé en moins d'une seconde");
        }
        try (SSLSocket s = connecter("APP-101")) {
            envoyer(s, "APP-101");
        } catch (IOException permise) { /* le serveur peut couper avant l'envoi */ }
        attendre(() -> serveur.appareilsRevoquesRefuses() == 1);
        assertEquals(1, serveur.appareilsRevoquesRefuses());
        assertEquals(1, recues.size(), "plus aucune mesure de l'appareil révoqué");

        assertTrue(new RegistreRevocations(depot).estRevoque("APP-101", serie), "la révocation survit à un redémarrage");
        assertFalse(registre.estRevoque("APP-101", "abc"), "un nouveau certificat du même appareil est accepté");
        assertTrue(registre.retablir("APP-101", serie));
        try (SSLSocket s = connecter("APP-101")) {
            envoyer(s, "APP-101");
            attendre(() -> recues.size() == 2);
        }
        assertEquals(2, recues.size());
    }

    @Test
    void revocationActiveMemeSiLaBaseEstEnPanne() {
        var registre = new RegistreRevocations(new com.medmon.persistance.RevocationRepository() {
            @Override public List<com.medmon.modele.Revocation> toutes() { return List.of(); }
            @Override public void ajouter(com.medmon.modele.Revocation r) { throw new com.medmon.persistance.PersistanceException("panne"); }
            @Override public boolean retirer(String a, String s) { return false; }
        });
        var r = new com.medmon.modele.Revocation("APP-101", com.medmon.modele.Revocation.TOUS, null, "admin", java.time.Instant.now());
        assertThrows(com.medmon.persistance.PersistanceException.class, () -> registre.revoquer(r));
        assertTrue(registre.estRevoque("APP-101", "123"));
    }
}
