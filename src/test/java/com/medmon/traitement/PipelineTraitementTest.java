package com.medmon.traitement;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.traitement.Fakes.FauxAlerteRepository;
import com.medmon.traitement.Fakes.FauxDiffuseur;
import com.medmon.traitement.Fakes.FauxMesureRepository;
import com.medmon.traitement.Fakes.Journal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class PipelineTraitementTest {
    private static final TypeParametre FC = TypeParametre.FREQUENCE_CARDIAQUE;

    private Journal journal;
    private FauxDiffuseur diffuseur;
    private FauxMesureRepository mesures;
    private FauxAlerteRepository alertes;
    private MoteurAlertes moteur;
    private PipelineTraitement pipeline;

    @BeforeEach
    void preparer() {
        journal = new Journal();
        diffuseur = new FauxDiffuseur(journal);
        mesures = new FauxMesureRepository(journal);
        alertes = new FauxAlerteRepository(journal);
        moteur = new MoteurAlertes(Map.of(FC, new Seuil(FC, 60, 100)));
        pipeline = new PipelineTraitement(moteur, mesures, alertes, diffuseur);
    }

    private static Mesure mesure(String patient, double valeur, long t) {
        return new Mesure("APP-" + patient, patient, "101", FC, valeur, Instant.ofEpochMilli(t));
    }

    /** Horodatage de la prochaine mesure : toujours croissant, une mesure de même heure serait un doublon. */
    private long t = 1;

    private void envoyer(String patient, double... valeurs) {
        for (double v : valeurs) pipeline.consommer(mesure(patient, v, t++));
    }

    @Test
    void sequenceHauteOuvertePuisFermee() {
        envoyer("P1", 70, 110, 115, 90);

        assertEquals(1, alertes.ouvertes.size());
        assertEquals(1, alertes.fermees.size());
        Alerte fermee = alertes.fermees.get(0);
        assertEquals(alertes.ouvertes.get(0).id(), fermee.id(), "la fermeture porte l'id de la base");
        assertEquals(NiveauAlerte.HAUTE, fermee.niveau());
        assertEquals(Instant.ofEpochMilli(4), fermee.fin());

        assertEquals(3, diffuseur.alertes.size());
        assertNull(diffuseur.alertes.get(0).id(), "affichée avant d'être enregistrée");
        assertEquals(alertes.ouvertes.get(0), diffuseur.alertes.get(1), "puis de nouveau, avec son id");
        assertFalse(diffuseur.alertes.get(2).estActive());
        assertEquals(4, diffuseur.mesures.size());
        assertEquals(4, mesures.mesures.size());
    }

    @Test
    void sequenceHauteFermeePuisBasseOuverte() {
        envoyer("P1", 70, 110, 45);

        assertEquals(List.of(NiveauAlerte.HAUTE, NiveauAlerte.BASSE),
                alertes.ouvertes.stream().map(Alerte::niveau).toList());
        assertEquals(1, alertes.fermees.size());
        assertEquals(NiveauAlerte.HAUTE, alertes.fermees.get(0).niveau());
        assertEquals(1, alertes.actives().size());
        assertEquals(NiveauAlerte.BASSE, alertes.actives().get(0).niveau());
        // Fermeture diffusée avant la nouvelle ouverture.
        List<String> evtAlertes = journal.evenements.stream().filter(e -> e.startsWith("diffusion-alerte")).toList();
        assertEquals(List.of("diffusion-alerte HAUTE ouverte", "diffusion-alerte HAUTE ouverte", // sans puis avec id
                "diffusion-alerte HAUTE fermee",
                "diffusion-alerte BASSE ouverte", "diffusion-alerte BASSE ouverte"), evtAlertes);
    }

    @Test
    void deuxPatientsIndependants() {
        pipeline.consommer(mesure("P1", 110, 1));
        pipeline.consommer(mesure("P2", 50, 1));
        pipeline.consommer(mesure("P1", 80, 2));
        pipeline.consommer(mesure("P2", 40, 2));

        assertEquals(2, alertes.ouvertes.size());
        assertEquals(1, alertes.fermees.size());
        assertEquals("P1", alertes.fermees.get(0).patientId());
        assertEquals(1, alertes.actives().size());
        assertEquals("P2", alertes.actives().get(0).patientId());
        assertEquals(NiveauAlerte.BASSE, alertes.actives().get(0).niveau());
    }

    @Test
    void diffusionAvantEnregistrement() {
        pipeline.consommer(mesure("P1", 110, 1));
        assertEquals(List.of("diffusion-mesure 110.0", "diffusion-alerte HAUTE ouverte", "base-ouvrir HAUTE",
                "diffusion-alerte HAUTE ouverte",
                "enregistrement-mesure 110.0"), journal.evenements);

        journal.evenements.clear();
        pipeline.consommer(mesure("P1", 80, 2));
        assertEquals(List.of("diffusion-mesure 80.0", "diffusion-alerte HAUTE fermee", "base-fermer HAUTE",
                "enregistrement-mesure 80.0"), journal.evenements);
    }

    @Test
    void diffusionContinueSiLaBaseEchoue() {
        mesures.enPanne = true;
        alertes.enPanne = true;

        assertDoesNotThrow(() -> envoyer("P1", 70, 110, 90));

        assertEquals(3, diffuseur.mesures.size(), "toutes les mesures sont diffusées");
        assertEquals(2, diffuseur.alertes.size(), "ouverture et fermeture diffusées malgré la panne");
        assertTrue(diffuseur.alertes.get(0).estActive());
        assertFalse(diffuseur.alertes.get(1).estActive());
        assertTrue(mesures.mesures.isEmpty());
    }

    @Test
    void alerteOuverteEtFermeePendantUnePanneEstRattrapeeEnBase() {
        alertes.enPanne = true;
        envoyer("P1", 70, 110, 90);              // ouverte puis fermée pendant la panne
        assertEquals(1, pipeline.alertesEnAttenteBase());
        assertEquals(0, pipeline.ecrireAlertes(), "base toujours en panne : rien n'est écrit");

        alertes.enPanne = false;
        assertEquals(2, pipeline.ecrireAlertes(), "l'ouverture, puis la fin");
        assertEquals(0, pipeline.alertesEnAttenteBase());
        assertEquals(1, alertes.ouvertes.size(), "l'alerte figure dans l'historique de la base");
        assertEquals(1, alertes.fermees.size(), "avec sa fin");
        assertEquals(alertes.ouvertes.get(0).id(), alertes.fermees.get(0).id());
        assertTrue(alertes.actives().isEmpty());
    }

    @Test
    void alerteEncoreActiveRattrapeePuisFermeeNormalement() {
        alertes.enPanne = true;
        envoyer("P1", 110);
        alertes.enPanne = false;
        pipeline.ecrireAlertes();
        assertEquals(1, alertes.actives().size());
        Alerte rattrapee = diffuseur.alertes.get(diffuseur.alertes.size() - 1);
        assertNotNull(rattrapee.id(), "l'écran reçoit l'alerte avec son id");
        envoyer("P1", 80);
        assertTrue(alertes.actives().isEmpty(), "la fermeture suit l'id rattrapé");
    }

    @Test
    void fermetureEchoueePuisRattrapee() {
        envoyer("P1", 110);
        alertes.enPanne = true;
        envoyer("P1", 80);
        assertEquals(1, pipeline.alertesEnAttenteBase());
        alertes.enPanne = false;
        assertEquals(1, pipeline.ecrireAlertes());
        assertTrue(alertes.actives().isEmpty());
    }

    @Test
    void retourDeLaBaseApresPanne() {
        mesures.enPanne = true;
        pipeline.consommer(mesure("P1", 70, 1));
        mesures.enPanne = false;
        pipeline.consommer(mesure("P1", 72, 2));
        assertEquals(1, mesures.mesures.size());
        assertEquals(2, diffuseur.mesures.size());
    }

    @Test
    void concurrentSansAlerteEnDouble() throws Exception {
        int nbPatients = 8;
        int nbMesures = 2000;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch depart = new CountDownLatch(1);
        List<Future<?>> taches = new ArrayList<>();
        try {
            // Plusieurs threads par patient, valeurs aléatoires dans / hors plage.
            for (int p = 0; p < nbPatients; p++) {
                String patient = "P" + p;
                for (int fil = 0; fil < 2; fil++) {
                    taches.add(pool.submit(() -> {
                        depart.await();
                        ThreadLocalRandom r = ThreadLocalRandom.current();
                        for (int i = 0; i < nbMesures; i++) {
                            double[] choix = {45, 80, 120};
                            pipeline.consommer(mesure(patient, choix[r.nextInt(3)], System.nanoTime()));
                        }
                        return null;
                    }));
                }
            }
            depart.countDown();
            for (Future<?> f : taches) f.get();
        } finally {
            pool.shutdownNow();
        }

        // Au plus une alerte active par patient, en base comme dans le moteur.
        Map<String, Long> activesParPatient = alertes.actives().stream()
                .collect(Collectors.groupingBy(Alerte::patientId, Collectors.counting()));
        activesParPatient.values().forEach(n -> assertEquals(1L, n));
        assertEquals(moteur.alertesActives().size(), alertes.actives().size());

        // Chaque fermeture porte un id valide, jamais deux fois le même.
        List<Long> idsFermes = alertes.fermees.stream().map(Alerte::id).toList();
        assertEquals(idsFermes.size(), idsFermes.stream().distinct().count(), "fermeture en double");
        assertEquals(alertes.ouvertes.size(), alertes.fermees.size() + alertes.actives().size());

        // Toutes les mesures diffusées et enregistrées.
        assertEquals(nbPatients * 2 * nbMesures, diffuseur.mesures.size());
        assertEquals(nbPatients * 2 * nbMesures, mesures.mesures.size());
    }

    @Test
    void appareilMuetLeveUneAlerteSignalPerduPuisLaFerme() {
        MoteurAlertes m = new MoteurAlertes(Map.of(FC, new Seuil(FC, 60, 100)), new ReglesAlerte(
                java.time.Duration.ZERO, java.time.Duration.ZERO, java.time.Duration.ZERO, Map.of(),
                java.time.Duration.ofSeconds(10)));
        PipelineTraitement p = new PipelineTraitement(m, mesures, alertes, diffuseur);
        p.consommer(mesure("P1", 72, 1));
        Instant maintenant = Instant.now();
        assertEquals(0, p.verifierSignaux(maintenant.plusSeconds(5)), "5 s : encore normal");
        assertEquals(1, p.verifierSignaux(maintenant.plusSeconds(11)));
        assertEquals(0, p.verifierSignaux(maintenant.plusSeconds(12)), "pas de doublon");
        assertEquals(1, alertes.actives().size());
        assertEquals(NiveauAlerte.SIGNAL_PERDU, alertes.actives().get(0).niveau());
        assertEquals(NiveauAlerte.SIGNAL_PERDU, diffuseur.alertes.get(diffuseur.alertes.size() - 1).niveau());

        p.consommer(mesure("P1", 73, 2));
        assertTrue(alertes.actives().isEmpty(), "le signal revient : alerte fermée");
    }

    @Test
    void uneMesureTardiveNeFermePasLAlerteEtNeChangePasLaValeurActuelle() {
        pipeline.consommer(mesure("P1", 120, 10_000));
        pipeline.consommer(mesure("P1", 70, 4_000));   // normale, mais plus ancienne
        assertEquals(1, moteur.alertesActives().size());
        assertTrue(alertes.fermees.isEmpty());
        assertEquals(120, pipeline.dernieresMesures().get(0).valeur());
        assertEquals(2, mesures.mesures.size(), "gardée dans l'historique");
        assertEquals(1, pipeline.mesuresTardives());
    }

    @Test
    void uneMesureRenvoyeeNEstCompteeQuUneFois() {
        for (int i = 0; i < 3; i++) pipeline.consommer(mesure("P1", 70, 10_000));
        assertEquals(1, mesures.mesures.size());
        assertEquals(1, diffuseur.mesures.size());
        assertEquals(2, pipeline.doublons());
    }

    /** Horloge du moniteur reculée : après quelques secondes, le patient est de nouveau surveillé. */
    @Test
    void uneHorlogeReculeeNeLaissePasLePatientSansSurveillance() throws Exception {
        pipeline.consommer(mesure("P1", 70, 30_000));
        pipeline.consommer(mesure("P1", 150, 10_000));
        assertTrue(moteur.alertesActives().isEmpty());
        Thread.sleep(PipelineTraitement.RECALAGE_HORLOGE.toMillis() + 50);
        pipeline.consommer(mesure("P1", 150, 15_000));
        assertEquals(1, moteur.alertesActives().size());
        pipeline.consommer(mesure("P1", 151, 16_000));
        assertEquals(151, pipeline.dernieresMesures().get(0).valeur());
    }
}
