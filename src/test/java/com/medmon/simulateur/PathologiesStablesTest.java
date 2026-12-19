package com.medmon.simulateur;

import com.medmon.config.Configuration;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Pathologie;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Même exigence que {@link PatientsStablesTest}, pour chaque pathologie : un patient malade mais stable, jugé avec les
 * seuils de SA pathologie, ne doit pas faire sonner le poste (moins d'une alerte pour 100 patients par heure), ni au
 * début du séjour (constantes de la maladie) ni à la sortie prévue (constantes du patient presque guéri).
 */
class PathologiesStablesTest {
    private static final int PATIENTS = 300;
    private static final Map<TypeParametre, Duration> PERIODES = new EnumMap<>(Map.of(
            TypeParametre.FREQUENCE_CARDIAQUE, Duration.ofSeconds(1),
            TypeParametre.SATURATION_OXYGENE, Duration.ofSeconds(1),
            TypeParametre.PRESSION_SYSTOLIQUE, Duration.ofSeconds(30),
            TypeParametre.PRESSION_DIASTOLIQUE, Duration.ofSeconds(30),
            TypeParametre.FREQUENCE_RESPIRATOIRE, Duration.ofSeconds(4),
            TypeParametre.TEMPERATURE, Duration.ofSeconds(60)));

    /** Mesures consécutives hors plage pour confirmer : 10 s de délai, une seule mesure pour la PA et la T°. */
    private static int confirmees(TypeParametre t, long periodeS) {
        return switch (t) {
            case PRESSION_SYSTOLIQUE, PRESSION_DIASTOLIQUE, TEMPERATURE -> 1;
            default -> (int) Math.ceil(10.0 / periodeS) + 1;   // FC, SpO2 : 11 ; FR (4 s) : 4
        };
    }

    private static double alertesParPatientHeure(Pathologie p, double progression, Map<TypeParametre, Seuil> defaut) {
        Map<TypeParametre, Seuil> seuils = p.seuils(defaut);
        int alertes = 0;
        for (int n = 0; n < PATIENTS; n++) {
            Random r = new Random(new Random(n * 31L + p.ordinal()).nextLong() ^ (n * 0x9E3779B97F4A7C15L));
            PhysiologiePatient phy = new PhysiologiePatient(p, PERIODES, r, 0);
            phy.evoluer(progression);
            List<AppareilSimule.Voie> voies = phy.voies();   // la diastolique suit la systolique : ordre des voies
            int[] suite = new int[voies.size()];
            boolean[] ouverte = new boolean[voies.size()];
            for (int s = 0; s < 3600; s++) {
                for (int i = 0; i < voies.size(); i++) {
                    AppareilSimule.Voie v = voies.get(i);
                    long periode = v.periode().toSeconds();
                    if (s % periode != 0) continue;
                    double val = v.generateur().suivante();
                    TypeParametre t = v.generateur().type();
                    Seuil seuil = seuils.get(t);
                    if (seuil == null) continue;
                    boolean hors = val < seuil.min() || val > seuil.max();
                    suite[i] = hors ? suite[i] + 1 : 0;
                    if (!ouverte[i] && suite[i] >= confirmees(t, periode)) { alertes++; ouverte[i] = true; }
                    if (!hors) ouverte[i] = false;
                }
            }
        }
        return alertes / (double) PATIENTS;
    }

    @Test
    void aucunePathologieNeSonneToutSeule() {
        Map<TypeParametre, Seuil> defaut = Configuration.charger(null).seuils();
        List<String> trop = new ArrayList<>();
        StringBuilder detail = new StringBuilder();
        for (Pathologie p : Pathologie.values()) {
            for (double progression : new double[] {0, 1}) {
                double x = alertesParPatientHeure(p, progression, defaut);
                detail.append(String.format("%s@%.0f %.3f; ", p, progression, x));
                if (x >= 0.01) trop.add(p + "@" + progression + " = " + x);
            }
        }
        assertTrue(trop.isEmpty(), "trop d'alertes spontanées : " + trop + "\n" + detail);
    }
}
