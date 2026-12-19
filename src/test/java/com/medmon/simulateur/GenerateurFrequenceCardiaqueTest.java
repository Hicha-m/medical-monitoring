package com.medmon.simulateur;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class GenerateurFrequenceCardiaqueTest {

    @Test
    void laBaseEstEntre65Et85() {
        for (long graine = 0; graine < 200; graine++) {
            double base = new GenerateurFrequenceCardiaque(new Random(graine), 0).base();
            assertTrue(base >= 65 && base <= 85, "base " + base);
        }
    }

    @Test
    void resteToujoursEntre30Et200() {
        // Probabilité d'anomalie élevée pour enchaîner beaucoup d'épisodes.
        for (long graine = 0; graine < 20; graine++) {
            GenerateurFrequenceCardiaque g = new GenerateurFrequenceCardiaque(new Random(graine), 0.3);
            for (int i = 0; i < 5_000; i++) {
                double v = g.suivante();
                assertTrue(v >= 30 && v <= 200, "valeur hors bornes : " + v);
            }
        }
    }

    @Test
    void sansAnomalieResteProcheDeLaBase() {
        GenerateurFrequenceCardiaque g = new GenerateurFrequenceCardiaque(new Random(42), 0);
        for (int i = 0; i < 5_000; i++) {
            double v = g.suivante();
            assertEquals(EtatPatient.NORMAL, g.etat());
            assertTrue(Math.abs(v - g.base()) < 15, "dérive trop forte : " + v + " pour une base " + g.base());
        }
    }

    @Test
    void episodeDeTachycardieDepasse100PuisRevientALaNormale() {
        GenerateurFrequenceCardiaque g = new GenerateurFrequenceCardiaque(new Random(7), 0);
        g.declencherEpisode(EtatPatient.EPISODE_HAUT);
        double max = 0;
        int mesures = 0;
        while (g.etat() == EtatPatient.EPISODE_HAUT) {
            max = Math.max(max, g.suivante());
            mesures++;
        }
        assertTrue(max > 100, "maximum de l'épisode : " + max);
        assertTrue(mesures >= 10 && mesures <= 20, "durée de l'épisode : " + mesures);
        for (int i = 0; i < 30; i++) g.suivante();
        assertTrue(g.suivante() < 100, "la FC aurait dû revenir à la normale");
    }

    @Test
    void episodeDeBradycardieDescendSous60() {
        GenerateurFrequenceCardiaque g = new GenerateurFrequenceCardiaque(new Random(7), 0);
        g.declencherEpisode(EtatPatient.EPISODE_BAS);
        double min = Double.MAX_VALUE;
        while (g.etat() == EtatPatient.EPISODE_BAS) min = Math.min(min, g.suivante());
        assertTrue(min < 60, "minimum de l'épisode : " + min);
    }

    @Test
    void lesEpisodesSeDeclenchentAleatoirement() {
        GenerateurFrequenceCardiaque g = new GenerateurFrequenceCardiaque(new Random(3), 0.02);
        boolean haut = false, bas = false;
        for (int i = 0; i < 20_000 && !(haut && bas); i++) {
            g.suivante();
            haut |= g.etat() == EtatPatient.EPISODE_HAUT;
            bas |= g.etat() == EtatPatient.EPISODE_BAS;
        }
        assertTrue(haut && bas, "tachycardie et bradycardie attendues");
    }

    @Test
    void memeGraineMemeSuite() {
        GenerateurFrequenceCardiaque a = new GenerateurFrequenceCardiaque(new Random(99), 0.05);
        GenerateurFrequenceCardiaque b = new GenerateurFrequenceCardiaque(new Random(99), 0.05);
        for (int i = 0; i < 500; i++) assertEquals(a.suivante(), b.suivante());
    }
}
