package com.medmon.simulateur;

import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class GenerateurPiloteTest {
    private final AtomicLong horloge = new AtomicLong(1_000_000);

    private GenerateurPilote fc() {
        return new GenerateurPilote(new GenerateurFrequenceCardiaque(new Random(1), 0), new Random(2), horloge::get);
    }

    @Test
    void automatique_par_defaut_puis_rampe_vers_la_consigne_et_maintien() {
        GenerateurPilote g = fc();
        double depart = g.suivante();
        assertTrue(depart > 55 && depart < 95, "valeur du simulateur : " + depart);
        assertFalse(g.pilote());

        g.fixer(160, 10_000);
        assertTrue(g.pilote());
        horloge.addAndGet(5_000);
        double milieu = g.suivante();
        assertTrue(milieu > depart + 20 && milieu < 150, "à mi-rampe : " + milieu);
        horloge.addAndGet(5_000);
        assertEquals(160, g.suivante(), 1.01, "cible atteinte (bruit de capteur ±1)");
        horloge.addAndGet(60_000);
        assertEquals(160, g.suivante(), 1.01, "la consigne est maintenue");
    }

    @Test
    void zero_sans_bruit_asystolie() {
        GenerateurPilote g = fc();
        g.suivante();
        g.fixer(0, 0);
        for (int i = 0; i < 20; i++) assertEquals(0, g.suivante(), "asystolie : exactement 0, jamais négatif");
    }

    @Test
    void relacher_revient_progressivement_puis_rend_la_main() {
        GenerateurPilote g = fc();
        g.suivante();
        g.fixer(180, 0);
        assertEquals(180, g.suivante(), 1.01);
        g.relacher(10_000);
        horloge.addAndGet(2_000);
        double v = g.suivante();
        assertTrue(v > 140, "retour progressif, pas de saut : " + v);
        horloge.addAndGet(8_000);
        double fin = g.suivante();
        assertTrue(fin < 100, "revenu à la valeur du simulateur : " + fin);
        assertFalse(g.pilote(), "automatique à la fin du retour");
    }

    @Test
    void une_consigne_posee_pendant_le_retour_n_est_pas_perdue() {
        GenerateurPilote g = fc();
        g.suivante();
        g.fixer(150, 0);
        g.suivante();
        g.relacher(0);
        g.fixer(40, 0);
        horloge.addAndGet(1_000);
        assertEquals(40, g.suivante(), 1.01);
        assertTrue(g.pilote());
    }

    @Test
    void diastolique_suit_la_systolique_pilotee() {
        var periodes = new java.util.LinkedHashMap<TypeParametre, java.time.Duration>();
        periodes.put(TypeParametre.PRESSION_SYSTOLIQUE, java.time.Duration.ofSeconds(30));
        periodes.put(TypeParametre.PRESSION_DIASTOLIQUE, java.time.Duration.ofSeconds(30));
        var voies = Simulateur.voies(periodes, new Random(3), 0);
        GenerateurPilote pas = (GenerateurPilote) voies.get(0).generateur();
        assertEquals(TypeParametre.PRESSION_SYSTOLIQUE, pas.type());
        pas.fixer(70, 0);
        pas.suivante();
        double pad = voies.get(1).generateur().suivante();
        assertTrue(pad < 50, "la diastolique suit la systolique pilotée (70) : " + pad);
    }
}
