package com.medmon.simulateur;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Un patient simulé SANS épisode ne doit pas faire sonner le poste : sinon le simulateur fabrique lui-même des
 * fausses alertes, et les scénarios « fausse alerte » de la régie ne prouvent plus rien.
 * Trouvé par les essais de la régie (docs/regie-essais.md) : des patients « stables » sonnaient. Avant correction,
 * par patient et par heure : SpO2 6,7 alertes (base tirée entre 95 et 99 : collée au seuil de 95), FR 3,1 (base 13,
 * bruit ±1), PAS 0,07, FC 0,02. Soit plus de 9 000 fausses alertes par heure à 1000 patients. Après : 0,002 au plus.
 * Règle reproduite : seuils par défaut de config.properties, délai de confirmation de 10 s (1 mesure pour la PA, T).
 */
class PatientsStablesTest {
    private static final int PATIENTS = 1000;

    private static double alertesParPatientHeure(Function<Random, GenerateurParametre> f, int periodeS, int confirmes,
                                                 double min, double max) {
        int alertes = 0;
        for (int p = 0; p < PATIENTS; p++) {
            // Graines brassées : des graines 0, 1, 2... donnent des premiers tirages presque identiques (même valeur de base).
            GenerateurParametre g = f.apply(new Random(new Random(p).nextLong() ^ (p * 0x9E3779B97F4A7C15L)));
            int suite = 0;
            boolean ouverte = false;
            for (int i = 0; i < 3600 / periodeS; i++) {
                double v = g.suivante();
                boolean hors = v < min || v > max;
                suite = hors ? suite + 1 : 0;
                if (!ouverte && suite >= confirmes) { alertes++; ouverte = true; }
                if (!hors) ouverte = false;
            }
        }
        return alertes / (double) PATIENTS;
    }

    @Test
    void moins_d_une_alerte_spontanee_pour_cent_patients_par_heure() {
        double fc = alertesParPatientHeure(r -> new GenerateurFrequenceCardiaque(r, 0), 1, 11, 60, 100);
        double spo2 = alertesParPatientHeure(r -> new GenerateurVital(GenerateurVital.SATURATION, r, 0), 1, 11, 95, 101);
        double fr = alertesParPatientHeure(r -> new GenerateurVital(GenerateurVital.RESPIRATION, r, 0), 4, 4, 12, 20);
        double pas = alertesParPatientHeure(r -> new GenerateurVital(GenerateurVital.SYSTOLIQUE, r, 0), 30, 1, 100, 140);
        double t = alertesParPatientHeure(r -> new GenerateurVital(GenerateurVital.TEMPERATURE, r, 0), 60, 1, 36, 38);
        String detail = String.format("FC %.3f, SpO2 %.3f, FR %.3f, PAS %.3f, T %.3f alertes/patient/h", fc, spo2, fr, pas, t);
        for (double x : new double[] {fc, spo2, fr, pas, t}) assertTrue(x < 0.01, detail);
    }
}
