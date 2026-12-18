package com.medmon.persistance;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class EcrivainParLotsTest {

    /** Base factice : enregistre les lots reçus, peut être mise en panne ou ralentie. */
    static final class BaseFactice implements MesureRepository {
        final List<List<Mesure>> lots = Collections.synchronizedList(new ArrayList<>());
        volatile boolean enPanne;
        volatile long lenteurMs;
        final AtomicInteger appels = new AtomicInteger();

        @Override public void enregistrer(Mesure m) { enregistrerLot(List.of(m)); }

        @Override public void enregistrerLot(List<Mesure> lot) {
            appels.incrementAndGet();
            if (lenteurMs > 0) try { Thread.sleep(lenteurMs); } catch (InterruptedException e) { throw new RuntimeException(e); }
            if (enPanne) throw new PersistanceException("base indisponible");
            lots.add(List.copyOf(lot));
        }

        int total() { synchronized (lots) { return lots.stream().mapToInt(List::size).sum(); } }

        @Override public List<Mesure> historique(String p, TypeParametre t, Instant d, Instant j) { return List.of(); }
    }

    private static Mesure mesure(int i) {
        return new Mesure("APP-1", "PAT-1", "101", TypeParametre.FREQUENCE_CARDIAQUE, i, Instant.ofEpochMilli(i));
    }

    private static void attendre(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long limite = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > limite) fail("condition non atteinte en 5 s");
            Thread.sleep(10);
        }
    }

    @Test
    void regroupeLesMesuresEnLotsDeTailleMaximale() throws Exception {
        BaseFactice base = new BaseFactice();
        base.lenteurMs = 50; // pendant l'écriture du premier lot, les suivantes s'accumulent
        try (EcrivainParLots e = new EcrivainParLots(base, 100, 1000, 10_000)) {
            for (int i = 0; i < 1000; i++) e.enregistrer(mesure(i));
            attendre(() -> base.total() == 1000);
            assertTrue(base.lots.stream().allMatch(l -> l.size() <= 100));
            assertTrue(base.lots.size() <= 12, "trop de lots : " + base.lots.size());
            assertEquals(1000, e.ecrites());
        }
    }

    @Test
    void ecritUnLotIncompletApresLeDelaiMaximal() throws Exception {
        BaseFactice base = new BaseFactice();
        try (EcrivainParLots e = new EcrivainParLots(base, 500, 50, 10_000)) {
            long debut = System.nanoTime();
            e.enregistrer(mesure(1));
            attendre(() -> base.total() == 1);
            long ms = (System.nanoTime() - debut) / 1_000_000;
            assertTrue(ms < 1000, "écrit au bout de " + ms + " ms");
        }
    }

    @Test
    void nePerdRienPendantUnePanneCourteDeLaBase() throws Exception {
        BaseFactice base = new BaseFactice();
        base.enPanne = true;
        try (EcrivainParLots e = new EcrivainParLots(base, 100, 10, 10_000)) {
            for (int i = 0; i < 500; i++) e.enregistrer(mesure(i));
            attendre(() -> e.echecs() >= 2);
            assertEquals(0, base.total());
            base.enPanne = false;
            attendre(() -> base.total() == 500);
            assertEquals(0, e.abandonnees());
        }
    }

    @Test
    void filePleineAbandonneLesPlusAnciennesSansBloquer() throws Exception {
        BaseFactice base = new BaseFactice();
        base.enPanne = true;
        try (EcrivainParLots e = new EcrivainParLots(base, 10, 10, 100)) {
            long debut = System.nanoTime();
            for (int i = 0; i < 1000; i++) e.enregistrer(mesure(i));
            assertTrue((System.nanoTime() - debut) / 1_000_000 < 1000, "enregistrer() a bloqué");
            assertTrue(e.abandonnees() >= 1000 - 100 - 10, "abandonnées : " + e.abandonnees());
            base.enPanne = false;
            attendre(() -> e.enAttente() == 0);
            // Ce sont les plus récentes qui ont été gardées.
            synchronized (base.lots) {
                assertEquals(999, base.lots.get(base.lots.size() - 1).get(base.lots.get(base.lots.size() - 1).size() - 1).valeur());
            }
        }
    }

    @Test
    void closeEcritCeQuiReste() {
        BaseFactice base = new BaseFactice();
        EcrivainParLots e = new EcrivainParLots(base, 1000, 60_000, 10_000);
        for (int i = 0; i < 300; i++) e.enregistrer(mesure(i));
        e.close();
        assertEquals(300, base.total());
        assertThrows(PersistanceException.class, () -> e.enregistrer(mesure(1)));
    }
}
