package com.medmon.traitement;

import com.medmon.modele.Alerte;
import com.medmon.modele.Gravite;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Escalade d'une alerte que personne n'acquitte : rappel, puis médecin (ADR 0023). */
class EscaladeTest {
    private static final Instant T0 = Instant.parse("2026-12-21T10:00:00Z");
    private final List<Alerte> actives = new ArrayList<>();
    private final List<Escalade.Evenement> publies = new ArrayList<>();
    private final Escalade escalade = nouvelle();

    private Escalade nouvelle() {
        return new Escalade(new Escalade.Delais(Duration.ofSeconds(60), Duration.ofSeconds(180)),
                new Escalade.Delais(Duration.ofSeconds(300), Duration.ofSeconds(900)), () -> actives, publies::add);
    }

    private static Alerte alerte(Long id, Gravite g) {
        return new Alerte(id, "PAT-001", "101", TypeParametre.SATURATION_OXYGENE, NiveauAlerte.BASSE, g, 85, T0, null);
    }

    private List<Integer> niveaux() { return publies.stream().map(Escalade.Evenement::niveau).toList(); }

    private void jusqua(int secondes) {
        for (int s = 0; s <= secondes; s++) escalade.verifier(T0.plusSeconds(s));
    }

    @Test
    void critiqueSansReponseRappelleUneFoisPuisAppelleLeMedecinUneFois() {
        actives.add(alerte(1L, Gravite.CRITIQUE));
        jusqua(59);
        assertEquals(List.of(), niveaux());
        jusqua(400);
        assertEquals(List.of(Escalade.RAPPEL, Escalade.MEDECIN), niveaux());
        assertEquals(T0.plusSeconds(60), publies.get(0).a());
        assertEquals(T0.plusSeconds(180), publies.get(1).a());
        assertEquals(Escalade.MEDECIN, escalade.enCours().getFirst().niveau());
    }

    @Test
    void avertissementMontePlusLentement() {
        actives.add(alerte(1L, Gravite.AVERTISSEMENT));
        jusqua(299);
        assertEquals(List.of(), niveaux());
        jusqua(900);
        assertEquals(List.of(Escalade.RAPPEL, Escalade.MEDECIN), niveaux());
    }

    @Test
    void acquittementArreteLEscalade() {
        actives.add(alerte(1L, Gravite.CRITIQUE));
        jusqua(70);
        escalade.acquitter(1);
        assertTrue(escalade.enCours().isEmpty(), "l'écran ne montre plus l'escalade tout de suite");
        escalade.verifier(T0.plusSeconds(1000));
        assertEquals(List.of(Escalade.RAPPEL), niveaux());
    }

    @Test
    void acquittementArriveAvantLePremierTourEstGarde() {
        escalade.acquitter(7);
        escalade.verifier(T0);
        actives.add(alerte(7L, Gravite.CRITIQUE));
        jusqua(300);
        assertEquals(List.of(), niveaux());
    }

    @Test
    void alerteFermeeNEscaladePlus() {
        actives.add(alerte(1L, Gravite.CRITIQUE));
        jusqua(70);
        actives.clear();
        escalade.verifier(T0.plusSeconds(200));
        assertEquals(List.of(Escalade.RAPPEL), niveaux());
        assertTrue(escalade.enCours().isEmpty());
    }

    @Test
    void aggravationApresAcquittementRepartDeZero() {
        actives.add(alerte(1L, Gravite.AVERTISSEMENT));
        escalade.verifier(T0);
        escalade.acquitter(1);
        actives.clear();
        actives.add(alerte(2L, Gravite.CRITIQUE));   // le moteur ouvre une nouvelle alerte
        for (int s = 100; s <= 161; s++) escalade.verifier(T0.plusSeconds(s));
        assertEquals(List.of(Escalade.RAPPEL), niveaux());
    }

    @Test
    void alerteSansIdEscaladeQuandMemePuisRecoitSonId() {
        actives.add(alerte(null, Gravite.CRITIQUE));   // base en panne
        jusqua(60);
        assertEquals(List.of(Escalade.RAPPEL), niveaux());
        actives.set(0, alerte(9L, Gravite.CRITIQUE));
        escalade.verifier(T0.plusSeconds(61));
        assertEquals(1, publies.size(), "pas de second rappel");
        assertEquals(9L, escalade.enCours().getFirst().alerte().id());
    }

    @Test
    void redemarrageNeRemetPasLeCompteurAZero() {
        actives.add(alerte(1L, Gravite.CRITIQUE));
        actives.add(new Alerte(2L, "PAT-002", "102", TypeParametre.FREQUENCE_CARDIAQUE, NiveauAlerte.HAUTE,
                Gravite.CRITIQUE, 170, T0, null));
        escalade.reprendre(List.copyOf(actives), List.of(2L));
        escalade.verifier(T0.plusSeconds(200));
        assertEquals(List.of(Escalade.MEDECIN), niveaux());
        assertEquals(1L, publies.getFirst().alerte().id(), "l'alerte déjà acquittée reste silencieuse");
    }

    @Test
    void delaisIncoherentsRefuses() {
        assertThrows(IllegalArgumentException.class,
                () -> new Escalade.Delais(Duration.ofSeconds(60), Duration.ofSeconds(60)));
        assertEquals(0, new Escalade.Delais(Duration.ZERO, Duration.ZERO).niveau(Duration.ofDays(1)), "0 = désactivé");
    }
}
