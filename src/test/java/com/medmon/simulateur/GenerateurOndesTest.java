package com.medmon.simulateur;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class GenerateurOndesTest {
    private static final int MORCEAU = 16;   // 256 ms

    private final GenerateurOndes g = new GenerateurOndes(new Random(3));

    private byte[][] courbes(double secondes, double fc, double systolique, boolean irregulier) {
        int n = (int) Math.ceil(secondes * 1000 / (MORCEAU * GenerateurOndes.PAS_POULS_MS));
        byte[] ecg = new byte[n * MORCEAU * 2], pouls = new byte[n * MORCEAU];
        for (int i = 0; i < n; i++) {
            var m = g.avancer(MORCEAU, fc, systolique, irregulier);
            System.arraycopy(m.ecg(), 0, ecg, i * MORCEAU * 2, MORCEAU * 2);
            System.arraycopy(m.pouls(), 0, pouls, i * MORCEAU, MORCEAU);
        }
        return new byte[][] {ecg, pouls};
    }

    /** Rangs des franchissements montants du seuil : un par battement. */
    private static List<Integer> montees(byte[] c, int seuil) {
        List<Integer> r = new ArrayList<>();
        for (int i = 1; i < c.length; i++) {
            if ((c[i - 1] & 255) < seuil && (c[i] & 255) >= seuil) r.add(i);
        }
        return r;
    }

    private static int amplitude(byte[] c) {
        int min = 255, max = 0;
        for (byte b : c) { min = Math.min(min, b & 255); max = Math.max(max, b & 255); }
        return max - min;
    }

    @ParameterizedTest
    @ValueSource(ints = {35, 60, 75, 110, 150, 200})
    void leTraceBatALaFrequenceAffichee(int fc) {
        courbes(5, fc, 120, false);
        byte[][] c = courbes(60, fc, 120, false);
        assertEquals(fc, montees(c[0], 160).size(), Math.max(2, fc * 0.03), "complexes QRS en une minute");
        assertEquals(fc, montees(c[1], 110).size(), Math.max(2, fc * 0.03), "ondes de pouls en une minute");
    }

    @Test
    void arretCardiaqueTracePlatPuisReprise() {
        courbes(10, 75, 120, false);
        courbes(3, 0, 120, false);
        byte[][] c = courbes(20, 0, 120, false);
        assertTrue(amplitude(c[0]) < 12, "ECG plat, seulement le bruit : " + amplitude(c[0]));
        assertEquals(0, amplitude(c[1]), "aucune onde de pouls");
        assertTrue(montees(courbes(10, 75, 120, false)[0], 160).size() >= 11, "le cœur repart");
    }

    @Test
    void uneFrequenceQuiRemonteNAttendPasLaFinDUnLongIntervalle() {
        courbes(10, 6, 120, false);
        assertTrue(montees(courbes(5, 120, 120, false)[0], 160).size() >= 8);
    }

    @Test
    void laFibrillationAtrialeEstIrreguliere() {
        assertTrue(dispersion(true) > 4 * dispersion(false));
    }

    private double dispersion(boolean irregulier) {
        List<Integer> m = montees(courbes(60, 100, 120, irregulier)[0], 165);
        double moyenne = (m.getLast() - m.getFirst()) / (double) (m.size() - 1), s = 0;
        for (int i = 1; i < m.size(); i++) s += Math.pow(m.get(i) - m.get(i - 1) - moyenne, 2);
        return Math.sqrt(s / (m.size() - 1)) / moyenne;
    }

    @Test
    void lOndeDePoulsSAplatitQuandLaTensionChute() {
        int normale = amplitude(courbes(10, 75, 120, false)[1]);
        courbes(3, 75, 55, false);
        assertTrue(amplitude(courbes(10, 75, 55, false)[1]) < normale / 2);
    }
}
