package com.medmon.traitement;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MoteurAlertesTest {
    private static final TypeParametre FC = TypeParametre.FREQUENCE_CARDIAQUE;

    private static MoteurAlertes moteur() {
        return new MoteurAlertes(Map.of(FC, new Seuil(FC, 60, 100)));
    }

    private static Mesure mesure(String patient, double valeur, long t) {
        return new Mesure("APP-" + patient, patient, "101", FC, valeur, Instant.ofEpochMilli(t));
    }

    @Test
    void alerteHauteOuvertePuisFermee() {
        MoteurAlertes m = moteur();
        assertTrue(m.evaluer(mesure("P1", 70, 1)).aucunChangement());

        ResultatEvaluation r = m.evaluer(mesure("P1", 110, 2));
        Alerte ouverte = r.alerteOuverte().orElseThrow();
        assertTrue(r.alerteFermee().isEmpty());
        assertEquals(NiveauAlerte.HAUTE, ouverte.niveau());
        assertEquals(110, ouverte.valeurDeclenchement());
        assertEquals(Instant.ofEpochMilli(2), ouverte.debut());
        assertTrue(ouverte.estActive());

        assertTrue(m.evaluer(mesure("P1", 115, 3)).aucunChangement(), "pas de doublon");

        r = m.evaluer(mesure("P1", 90, 4));
        Alerte fermee = r.alerteFermee().orElseThrow();
        assertTrue(r.alerteOuverte().isEmpty());
        assertEquals(Instant.ofEpochMilli(4), fermee.fin());
        assertEquals(Instant.ofEpochMilli(2), fermee.debut());
        assertTrue(m.alertesActives().isEmpty());
    }

    @Test
    void changementDeNiveauFermeEtOuvre() {
        MoteurAlertes m = moteur();
        m.evaluer(mesure("P1", 70, 1));
        m.evaluer(mesure("P1", 110, 2));
        ResultatEvaluation r = m.evaluer(mesure("P1", 45, 3));
        assertEquals(NiveauAlerte.HAUTE, r.alerteFermee().orElseThrow().niveau());
        assertEquals(Instant.ofEpochMilli(3), r.fermee().fin());
        assertEquals(NiveauAlerte.BASSE, r.alerteOuverte().orElseThrow().niveau());
        assertEquals(1, m.alertesActives().size());
    }

    @Test
    void patientsIndependants() {
        MoteurAlertes m = moteur();
        assertTrue(m.evaluer(mesure("P1", 110, 1)).alerteOuverte().isPresent());
        assertTrue(m.evaluer(mesure("P2", 120, 1)).alerteOuverte().isPresent());
        assertTrue(m.evaluer(mesure("P2", 80, 2)).alerteFermee().isPresent());
        assertTrue(m.evaluer(mesure("P1", 111, 2)).aucunChangement(), "P1 toujours en alerte");
        assertEquals(1, m.alertesActives().size());
        assertEquals("P1", m.alertesActives().get(0).patientId());
    }

    @Test
    void bornesIncluses() {
        MoteurAlertes m = moteur();
        assertTrue(m.evaluer(mesure("P1", 60, 1)).aucunChangement());
        assertTrue(m.evaluer(mesure("P1", 100, 2)).aucunChangement());
    }

    @Test
    void typeSansSeuilNeDeclenchePas() {
        MoteurAlertes m = new MoteurAlertes(Map.of());
        assertTrue(m.evaluer(mesure("P1", 500, 1)).aucunChangement());
        assertTrue(m.alertesActives().isEmpty());
    }

    @Test
    void idEnregistrePourLaFermeture() {
        MoteurAlertes m = moteur();
        Alerte ouverte = m.evaluer(mesure("P1", 110, 1)).ouverte();
        Alerte avecId = m.enregistrerId(ouverte, 42);
        assertEquals(42L, avecId.id());
        assertEquals(42L, m.evaluer(mesure("P1", 80, 2)).fermee().id());
    }

    @Test
    void remplacerSeuilsSansRedemarrer() {
        MoteurAlertes m = moteur();
        assertTrue(m.evaluer(mesure("P1", 105, 1)).alerteOuverte().isPresent());
        m.remplacerSeuils(Map.of(FC, new Seuil(FC, 50, 110)));
        assertTrue(m.evaluer(mesure("P1", 105, 2)).alerteFermee().isPresent());
        assertTrue(m.evaluer(mesure("P1", 55, 3)).aucunChangement());
        assertEquals(new Seuil(FC, 50, 110), m.seuils().get(FC));
    }

    @Test
    void restaurerReprendLesAlertesEtSignaleLesDoublons() {
        MoteurAlertes m = moteur();
        Alerte ancienne = new Alerte(1L, "P1", "101", FC, NiveauAlerte.HAUTE, 110, Instant.ofEpochMilli(1), null);
        Alerte recente = new Alerte(2L, "P1", "101", FC, NiveauAlerte.HAUTE, 120, Instant.ofEpochMilli(5), null);
        assertEquals(java.util.List.of(ancienne), m.restaurer(java.util.List.of(ancienne, recente)));
        // La mesure suivante dans la plage ferme l'alerte restaurée, avec son id.
        var r = m.evaluer(mesure("P1", 80, 10));
        assertEquals(2L, r.fermee().id());
        assertTrue(m.alertesActives().isEmpty());
    }

    @Test
    void delaisParParametre() {
        TypeParametre pas = TypeParametre.PRESSION_SYSTOLIQUE;
        var regles = new ReglesAlerte(java.time.Duration.ofSeconds(10), java.time.Duration.ofSeconds(3),
                java.time.Duration.ZERO, Map.of(), java.time.Duration.ofSeconds(10),
                Map.of(pas, java.time.Duration.ZERO), Map.of(pas, java.time.Duration.ofSeconds(95)));
        MoteurAlertes m = new MoteurAlertes(Map.of(FC, new Seuil(FC, 60, 100), pas, new Seuil(pas, 100, 140)), regles);
        var une = m.evaluer(new Mesure("A", "P1", "101", pas, 160, Instant.ofEpochSecond(100)));
        assertTrue(une.alerteOuverte().isPresent(), "une seule mesure de brassard suffit");
        assertTrue(m.evaluer(mesure("P1", 130, 100_000)).aucunChangement(), "la FC attend toujours 10 s");
        assertEquals(java.time.Duration.ofSeconds(95), regles.delaiPerteSignal(pas));
        assertEquals(java.time.Duration.ofSeconds(10), regles.delaiPerteSignal(FC));
        assertEquals(java.time.Duration.ZERO, regles.delaiConfirmationCritique(pas), "jamais plus long que l'avertissement");
    }
}
