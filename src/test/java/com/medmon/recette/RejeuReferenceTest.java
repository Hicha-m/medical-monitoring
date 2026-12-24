package com.medmon.recette;

import com.medmon.app.PosteSurveillance;
import com.medmon.config.Configuration;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Mouvement;
import com.medmon.patients.Sejour;
import com.medmon.reception.ContexteTls;
import com.medmon.simulateur.RejeuReference;
import com.medmon.simulateur.RejeuReference.Bilan;
import com.medmon.simulateur.RejeuReference.Observation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Rejeu du jeu de données de référence des consignes (docs/jeu-de-reference.md) sur le vrai poste, en TLS mutuel, quatre
 * fois plus vite que le temps réel. Ce qui est relu en base est comparé ligne à ligne aux fichiers.
 */
class RejeuReferenceTest {
    private static final Path JEU = Path.of("reference-v1");
    private static final char[] MDP = "changeit".toCharArray();
    private static final int VITESSE = 4;

    @TempDir
    static Path dossier;
    private static PosteSurveillance poste;
    private static RejeuReference rejeu;

    @BeforeAll
    static void demarrer() throws Exception {
        List<String> moniteurs = new ArrayList<>();
        IntStream.rangeClosed(1, 6).forEach(i -> moniteurs.add("SYN-REA-MON-%03d".formatted(i)));
        IntStream.rangeClosed(1, 16).forEach(i -> moniteurs.add("LOAD-MON-%03d".formatted(i)));
        Path certs = dossier.resolve("certs");
        ProcessBuilder pb = new ProcessBuilder("bash", "scripts/generer-certificat.sh", "0").redirectErrorStream(true);
        pb.environment().put("MEDMON_CERTS_DIR", certs.toString());
        pb.environment().put("MEDMON_CERTS_NOMS", String.join(" ", moniteurs));
        pb.environment().put("PATH", Path.of(System.getProperty("java.home"), "bin") + ":" + System.getenv("PATH"));
        Process p = pb.start();
        String sortie = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(180, TimeUnit.SECONDS) && p.exitValue() == 0, sortie);

        Path conf = dossier.resolve("rejeu.properties");
        Files.writeString(conf, String.join("\n",
                "web.port=0", "reception.port=0", "db.type=sqlite", "db.url=jdbc:sqlite:" + dossier.resolve("rejeu.db"),
                "db.chiffrement.fichierCle=" + dossier.resolve("cle.key"), "web.comptes=" + dossier.resolve("comptes.properties"),
                "tls.keystore=" + certs.resolve("serveur.p12"), "tls.truststore=" + certs.resolve("autorite.p12"),
                // Coupures de 10 s rejouées en 2,5 s : délai de perte de signal raccourci d'autant.
                "alertes.delaiPerteSignalMs=1500", "alertes.delaiPerteSignalMs.FREQUENCE_RESPIRATOIRE=1500"));
        poste = new PosteSurveillance(Configuration.charger(conf));
        poste.demarrer();
        rejeu = new RejeuReference(JEU, id -> ContexteTls.client(certs.resolve("autorite.p12"), MDP,
                certs.resolve("appareils").resolve(id + ".p12"), MDP), "localhost", poste.portReception(), VITESSE);
    }

    @AfterAll
    static void arreter() { if (poste != null) poste.close(); }

    private static void attendre(String quoi, BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < fin, "pas arrivé à temps : " + quoi);
            Thread.sleep(20);
        }
    }

    /** Pour chaque patient et paramètre : exactement les valeurs du fichier, dans l'ordre et à la bonne heure. */
    private static void comparer(Bilan b, String fichier, java.util.function.BiPredicate<String, Integer> recue) throws Exception {
        List<Observation> attendues = rejeu.observations(fichier).stream().filter(o -> recue.test(o.appareil(), o.seconde())).toList();
        assertEquals(attendues.size(), b.envoyees());
        assertEquals(rejeu.observations(fichier).size() - attendues.size(), b.nonEnvoyees());
        Instant de = b.depart().minusMillis(100), a = b.depart().plusSeconds(60);
        int relues = 0;
        for (String patient : attendues.stream().map(Observation::patient).distinct().toList()) {
            for (TypeParametre type : attendues.stream().map(Observation::type).distinct().toList()) {
                List<Observation> voulu = attendues.stream().filter(o -> o.patient().equals(patient) && o.type() == type).toList();
                attendre("mesures de " + patient, () -> poste.repositories().mesures().historique(patient, type, de, a).size() >= voulu.size());
                List<Mesure> lu = poste.repositories().mesures().historique(patient, type, de, a);
                assertEquals(voulu.stream().map(Observation::valeur).toList(), lu.stream().map(Mesure::valeur).toList(), patient + " " + type);
                for (int i = 0; i < lu.size(); i++) {
                    Instant heure = b.depart().plusMillis(voulu.get(i).seconde() * 1000L / VITESSE);
                    assertTrue(Duration.between(heure, lu.get(i).horodatage()).abs().toMillis() <= 100, patient + " " + type + " n° " + i);
                }
                relues += lu.size();
            }
        }
        assertEquals(attendues.size(), relues);
    }

    private static List<Alerte> alertes(Bilan b, String patient) {
        return poste.repositories().alertes().duPatient(patient, b.depart().minusSeconds(1), b.depart().plusSeconds(60));
    }

    private static void sejoursClos(Bilan b) throws Exception {
        for (String id : b.sejours()) {
            attendre("sortie de " + id, () -> poste.repositories().sejours().parId(id).filter(s -> !s.enCours()).isPresent());
        }
    }

    @Test
    void copieFideleDuJeuDesConsignes() throws Exception {
        for (String ligne : Files.readAllLines(JEU.resolve("SHA256SUMS"))) {
            String[] p = ligne.split("  ");
            byte[] h = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(JEU.resolve(p[1])));
            assertEquals(p[0], HexFormat.of().formatHex(h), p[1]);
        }
    }

    /** Les deux jeux de mesures en même temps : 22 moniteurs, 6 600 mesures. */
    @Test
    void refRea6EtLoad16_ensemble() throws Exception {
        long rejetees = poste.reception().lignesRejetees() + poste.reception().mesuresLimitees();
        var charge = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try { return rejeu.rejouer("LOAD-16"); } catch (Exception e) { throw new java.util.concurrent.CompletionException(e); }
        });
        Bilan b = rejeu.rejouer("REF-REA-6");
        Bilan l = charge.get();

        assertEquals(1800, b.envoyees());
        comparer(b, "rea_6beds_measurements.csv", (appareil, s) -> true);
        sejoursClos(b);
        for (int i = 0; i < 6; i++) {
            Sejour s = poste.repositories().sejours().parId(b.sejours().get(i)).orElseThrow();
            assertEquals("SYN-REA-PAT-00" + (i + 1), s.patient().ipp());
            assertEquals("REA-BED-0" + (i + 1), s.lit());
            assertEquals("SYN-REA-MON-00" + (i + 1), s.appareilId());
            assertEquals(List.of(), alertes(b, s.patient().ipp()));
        }
        assertEquals(4800, l.envoyees());
        assertEquals(16, l.sejours().size());
        comparer(l, "load_16_monitor_measurements.csv", (appareil, s) -> true);
        sejoursClos(l);
        assertEquals(rejetees, poste.reception().lignesRejetees() + poste.reception().mesuresLimitees());
    }

    /** Moniteur 3 coupé de 10 à 20 s, lien avec la centrale coupé de 25 à 35 s. */
    @Test
    void tech01_coupures() throws Exception {
        IntPredicate centrale = s -> s >= 25 && s < 35, moniteur3 = s -> s >= 10 && s < 20;
        long perduesAvant = poste.reception().sequences().totalPerdues();
        Bilan b = rejeu.rejouer("TECH-01");
        assertEquals(1450, b.envoyees());
        assertEquals(350, poste.reception().sequences().totalPerdues() - perduesAvant, "le poste compte lui-même les mesures perdues");
        comparer(b, "rea_6beds_measurements.csv",
                (appareil, s) -> !centrale.test(s) && !(appareil.equals("SYN-REA-MON-003") && moniteur3.test(s)));
        sejoursClos(b);
        for (int i = 1; i <= 6; i++) {
            List<Alerte> a = alertes(b, "SYN-REA-PAT-00" + i);
            assertTrue(a.stream().allMatch(x -> x.niveau().estTechnique() && x.fin() != null), "alertes techniques seulement, refermées : " + a);
            assertEquals(i == 3 ? 2 : 1, a.stream().filter(x -> x.type() == TypeParametre.FREQUENCE_CARDIAQUE).count(), "patient " + i + " : " + a);
        }
    }

    @Test
    void map01_parcoursMimic() throws Exception {
        Bilan b = rejeu.rejouer("MAP-01");
        sejoursClos(b);
        String id = b.sejours().getFirst();
        List<Mouvement> m = poste.repositories().sejours().mouvements(id);
        assertEquals(List.of("UNIT-URG URG-BOX-02 URG-BED-02", "UNIT-REA-ADU REA-CH-03 REA-BED-03", "UNIT-MED-TRAUMA MED-TR-CH-04 MED-TR-BED-04"),
                m.stream().map(x -> x.unite() + " " + x.chambre() + " " + x.lit()).toList());
        // 3 h 07 puis 22 h 41 min 12 s sur 67 h 56 min 32 s, ramenées à 15 s.
        assertEquals(688, Duration.between(b.depart(), m.get(1).debut()).toMillis(), 500);
        assertEquals(5009, Duration.between(b.depart(), m.get(2).debut()).toMillis(), 500);
        assertTrue(poste.repositories().sejours().parId(id).orElseThrow().motif().contains("28710730"), "provenance gardée");
    }
}
