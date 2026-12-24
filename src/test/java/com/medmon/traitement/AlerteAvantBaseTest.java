package com.medmon.traitement;

import com.medmon.modele.Alerte;
import com.medmon.modele.Gravite;
import com.medmon.modele.Mesure;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.AlerteRepository;
import com.medmon.traitement.Fakes.FauxAlerteRepository;
import com.medmon.traitement.Fakes.FauxDiffuseur;
import com.medmon.traitement.Fakes.FauxMesureRepository;
import com.medmon.traitement.Fakes.Journal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** L'écran avant la base (ADR 0033) : l'écrivain d'alertes est un thread à part, et la base peut être bloquée. */
@Timeout(20)
class AlerteAvantBaseTest {
    private static final TypeParametre FC = TypeParametre.FREQUENCE_CARDIAQUE;

    /** Base qui ne répond qu'une fois ouverte la porte. */
    private static final class BaseBloquee implements AlerteRepository {
        final FauxAlerteRepository cible = new FauxAlerteRepository(new Journal());
        final CountDownLatch porte = new CountDownLatch(1);
        final List<String> chambres = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile String patientRefuse;

        private void attendre() {
            try {
                porte.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override public Alerte ouvrir(Alerte a) {
            attendre();
            if (a.patientId().equals(patientRefuse)) throw new IllegalStateException("ligne refusée");
            return cible.ouvrir(a);
        }
        @Override public void fermer(Alerte a) { attendre(); cible.fermer(a); }
        @Override public List<Alerte> actives() { return cible.actives(); }
        @Override public void deplacer(String patientId, String chambre) { chambres.add(patientId + "→" + chambre); }
    }

    private final Journal journal = new Journal();
    private final FauxDiffuseur diffuseur = new FauxDiffuseur(journal);
    private final BaseBloquee base = new BaseBloquee();
    private final MoteurAlertes moteur = new MoteurAlertes(Map.of(FC, new Seuil(FC, 60, 100, 40, 150)));
    private final ExecutorService ecrivain = Executors.newSingleThreadExecutor();
    private final PipelineTraitement pipeline = new PipelineTraitement(moteur, new FauxMesureRepository(journal), base,
            diffuseur, ecrivain);

    @AfterEach
    void arreter() {
        base.porte.countDown();
        ecrivain.shutdownNow();
    }

    private void envoyer(String patient, double valeur, long t) {
        pipeline.consommer(new Mesure("APP-" + patient, patient, "101", FC, valeur, Instant.ofEpochMilli(t)));
    }

    private static void attendre(BooleanSupplier condition) throws InterruptedException {
        while (!condition.getAsBoolean()) Thread.sleep(5);   // borné par @Timeout
    }

    @Test
    void lAlerteEtLesMesuresSuivantesNAttendentPasUneBaseBloquee() throws Exception {
        envoyer("P1", 120, 1);
        envoyer("P1", 121, 2);   // le même patient continue d'être suivi à l'écran

        assertEquals(1, diffuseur.alertes.size());
        assertNull(diffuseur.alertes.get(0).id());
        assertEquals(2, diffuseur.mesures.size());
        assertTrue(base.cible.ouvertes.isEmpty());
        assertEquals(1, pipeline.alertesNonEnregistrees().size(), "un écran qui s'ouvre maintenant la verra");
        assertFalse(pipeline.ecritureEnRetard(Duration.ofMinutes(1)));
        assertTrue(pipeline.ecritureEnRetard(Duration.ZERO));

        base.porte.countDown();
        attendre(() -> diffuseur.alertes.size() == 2);
        assertEquals(base.cible.ouvertes.get(0), diffuseur.alertes.get(1), "diffusée de nouveau avec son numéro");
        assertEquals(diffuseur.alertes.get(1).id(), moteur.alertesActives().get(0).id());
        assertTrue(pipeline.alertesNonEnregistrees().isEmpty());
        assertEquals(0, pipeline.alertesEnAttenteBase());
    }

    @Test
    void uneAlerteAggraveePuisTermineePendantLeBlocageEstEcriteEnEntierEtDansLOrdre() throws Exception {
        envoyer("P1", 120, 1);   // avertissement
        envoyer("P1", 160, 2);   // aggravé en critique
        envoyer("P1", 80, 3);    // retour à la normale
        assertTrue(moteur.alertesActives().isEmpty());

        base.porte.countDown();
        attendre(() -> base.cible.fermees.size() == 2);
        assertEquals(List.of(Gravite.AVERTISSEMENT, Gravite.CRITIQUE),
                base.cible.ouvertes.stream().map(Alerte::gravite).toList());
        assertTrue(base.cible.actives().isEmpty());
        assertEquals(List.of(Instant.ofEpochMilli(2), Instant.ofEpochMilli(3)),
                base.cible.fermees.stream().map(Alerte::fin).toList());
    }

    @Test
    void unPatientTransferePendantLeBlocageEstSuiviDansSaNouvelleChambre() throws Exception {
        envoyer("P1", 120, 1);
        pipeline.deplacerPatient("P1", "205", "APP-205");
        assertEquals("205", diffuseur.alertes.get(1).chambre(), "l'écran suit tout de suite");
        base.chambres.clear();

        base.porte.countDown();
        attendre(() -> pipeline.alertesEnAttenteBase() == 0 && !base.chambres.isEmpty());
        assertEquals(List.of("P1→205"), base.chambres, "la ligne écrite avec l'ancienne chambre est corrigée");
        assertEquals("205", moteur.alertesActives().get(0).chambre());
        assertNotNull(moteur.alertesActives().get(0).id());
    }

    @Test
    void uneAlerteQueLaBaseRefuseNeBloquePasLesAutres() {
        base.porte.countDown();
        base.patientRefuse = "P1";
        // Écrivain direct : chaque appel est un essai.
        PipelineTraitement direct = new PipelineTraitement(moteur, new FauxMesureRepository(journal), base, diffuseur);
        direct.consommer(new Mesure("APP-1", "P1", "101", FC, 120, Instant.ofEpochMilli(1)));
        direct.consommer(new Mesure("APP-2", "P2", "102", FC, 120, Instant.ofEpochMilli(1)));
        for (int i = 0; i <= PipelineTraitement.ECHECS_AVANT_REPORT; i++) direct.ecrireAlertes();
        assertEquals(List.of("P2"), base.cible.ouvertes.stream().map(Alerte::patientId).toList());
        assertEquals(1, direct.alertesEnAttenteBase(), "la refusée est gardée, et réessayée");
    }
}
