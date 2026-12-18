package com.medmon.web;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

class DiffuseurSseTest {
    private static final Mesure MESURE = new Mesure("APP-101", "PAT-001", "101",
            TypeParametre.FREQUENCE_CARDIAQUE, 72, Instant.ofEpochMilli(1766080000000L));

    @Test
    void formatExactDesEvenements() throws Exception {
        try (DiffuseurSse d = new DiffuseurSse()) {
            ByteArrayOutputStream sortie = new ByteArrayOutputStream();
            DiffuseurSse.Client client = d.inscrire(sortie);
            d.publierMesure(MESURE);
            Alerte a = new Alerte(3L, "PAT-001", "101", TypeParametre.FREQUENCE_CARDIAQUE, NiveauAlerte.BASSE,
                    48, Instant.ofEpochMilli(1000), null);
            d.publierAlerte(a);
            d.envoyerPing();
            client.attendreVidage(2000);
            assertEquals("event: mesure\ndata: " + Json.mesure(MESURE) + "\n\n"
                            + "event: alerte\ndata: " + Json.alerte(a) + "\n\n"
                            + ": ping\n\n",
                    sortie.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void retireLesClientsDeconnectes() {
        try (DiffuseurSse d = new DiffuseurSse(0, 15, 10)) {   // mode synchrone : retrait immédiat
            ByteArrayOutputStream bon = new ByteArrayOutputStream();
            d.inscrire(bon);
            d.inscrire(new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("connexion fermée");
                }
            });
            assertEquals(2, d.nombreClients());
            d.publierMesure(MESURE);
            assertEquals(1, d.nombreClients());
            d.publierMesure(MESURE);
            assertEquals(2 * ("event: mesure\ndata: " + Json.mesure(MESURE) + "\n\n").length(),
                    bon.toString(StandardCharsets.UTF_8).length());
        }
    }

    @Test
    void fermerLibereLesClients() throws Exception {
        DiffuseurSse d = new DiffuseurSse();
        DiffuseurSse.Client c = d.inscrire(new ByteArrayOutputStream());
        d.close();
        c.attendreFin();   // ne bloque pas
        assertEquals(0, d.nombreClients());
    }

    @Test
    void unClientLentNeBloquePasLaPublicationEtEstDeconnecte() throws Exception {
        CountDownLatch debloquer = new CountDownLatch(1);
        try (DiffuseurSse d = new DiffuseurSse(100, 15, 10)) {
            d.inscrire(new OutputStream() {          // navigateur gelé : chaque écriture bloque
                @Override
                public void write(int b) throws IOException {
                    try { debloquer.await(); } catch (InterruptedException e) { throw new IOException(e); }
                }
            });
            long debut = System.nanoTime();
            for (int i = 0; i < 1000; i++) d.publierMesure(MESURE);
            long dureeMs = (System.nanoTime() - debut) / 1_000_000;
            assertTrue(dureeMs < 1000, "la publication a été bloquée " + dureeMs + " ms");
            assertEquals(1, d.clientsTropLents());
            assertEquals(0, d.nombreClients());
        } finally {
            debloquer.countDown();
        }
    }

    @Test
    void refuseAuDelaDuNombreMaximalDeClients() {
        try (DiffuseurSse d = new DiffuseurSse(10, 15, 2)) {
            assertNotNull(d.inscrire(new ByteArrayOutputStream()));
            assertNotNull(d.inscrire(new ByteArrayOutputStream()));
            assertNull(d.inscrire(new ByteArrayOutputStream()));
        }
    }
}
