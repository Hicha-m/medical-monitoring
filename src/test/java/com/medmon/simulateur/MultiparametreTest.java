package com.medmon.simulateur;

import com.medmon.config.Configuration;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Simulateur multiparamètre : plages réalistes, tension cohérente, périodes par paramètre. */
class MultiparametreTest {

    @Test
    void chaqueProfilResteDansLaPlagePlausibleDuParametre() {
        for (var p : List.of(GenerateurVital.SATURATION, GenerateurVital.SYSTOLIQUE, GenerateurVital.RESPIRATION,
                GenerateurVital.TEMPERATURE)) {
            GenerateurVital g = new GenerateurVital(p, new Random(7), 0.05);
            for (int i = 0; i < 5000; i++) {
                double v = g.suivante();
                assertTrue(v >= p.type().plausibleMin() && v <= p.type().plausibleMax(), p.type() + " : " + v);
            }
        }
    }

    @Test
    void saturationNeDepassePas100EtConnaitDesDesaturations() {
        GenerateurVital g = new GenerateurVital(GenerateurVital.SATURATION, new Random(3), 0);
        g.declencherEpisode(com.medmon.simulateur.EtatPatient.EPISODE_BAS);
        double min = 100;
        for (int i = 0; i < 10; i++) min = Math.min(min, g.suivante());
        assertTrue(min < 92, "une désaturation passe sous le seuil critique : " + min);
    }

    @Test
    void diastoliqueToujoursSousLaSystoliqueEtSuitSesEpisodes() {
        Random r = new Random(11);
        GenerateurVital pas = new GenerateurVital(GenerateurVital.SYSTOLIQUE, r, 0.1);
        GenerateurDiastolique pad = new GenerateurDiastolique(pas, r);
        for (int i = 0; i < 5000; i++) {
            double s = pas.suivante();
            double d = pad.suivante();
            assertTrue(d <= s - 20, "PAD " + d + " / PAS " + s);
        }
        pas.declencherEpisode(com.medmon.simulateur.EtatPatient.EPISODE_HAUT);
        double max = 0;
        for (int i = 0; i < 10; i++) { pas.suivante(); max = Math.max(max, pad.suivante()); }
        assertTrue(max > 90, "une poussée hypertensive fait aussi monter la diastolique : " + max);
    }

    @Test
    void periodesParParametreEtDiastoliqueJusteApresLaSystolique() {
        Properties p = new Properties();
        p.setProperty("simulateur.parametres", "PRESSION_DIASTOLIQUE,FREQUENCE_CARDIAQUE,PRESSION_SYSTOLIQUE");
        p.setProperty("simulateur.periodeMs.PRESSION_SYSTOLIQUE", "30000");
        Map<TypeParametre, Duration> periodes = Simulateur.periodes(Configuration.depuis(p), Duration.ofSeconds(1));
        assertEquals(List.of(TypeParametre.FREQUENCE_CARDIAQUE, TypeParametre.PRESSION_SYSTOLIQUE,
                TypeParametre.PRESSION_DIASTOLIQUE), List.copyOf(periodes.keySet()));
        assertEquals(Duration.ofSeconds(1), periodes.get(TypeParametre.FREQUENCE_CARDIAQUE));
        assertEquals(Duration.ofSeconds(30), periodes.get(TypeParametre.PRESSION_DIASTOLIQUE), "même brassard");
    }

    @Test
    void configurationLivreeEnvoieLesSixParametres() {
        var periodes = Simulateur.periodes(Configuration.charger(null), Duration.ofSeconds(1));
        assertEquals(TypeParametre.values().length, periodes.size());
        assertTrue(Configuration.charger(null).seuils().keySet().containsAll(periodes.keySet()),
                "chaque paramètre simulé a ses seuils");
    }
}
