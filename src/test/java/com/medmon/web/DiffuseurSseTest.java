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

import static org.junit.jupiter.api.Assertions.assertEquals;

class DiffuseurSseTest {
    private static final Mesure MESURE = new Mesure("APP-101", "PAT-001", "101",
            TypeParametre.FREQUENCE_CARDIAQUE, 72, Instant.ofEpochMilli(1766080000000L));

    @Test
    void formatExactDesEvenements() {
        try (DiffuseurSse d = new DiffuseurSse()) {
            ByteArrayOutputStream sortie = new ByteArrayOutputStream();
            d.inscrire(sortie);
            d.publierMesure(MESURE);
            Alerte a = new Alerte(3L, "PAT-001", "101", TypeParametre.FREQUENCE_CARDIAQUE, NiveauAlerte.BASSE,
                    48, Instant.ofEpochMilli(1000), null);
            d.publierAlerte(a);
            d.envoyerPing();
            assertEquals("event: mesure\ndata: " + Json.mesure(MESURE) + "\n\n"
                            + "event: alerte\ndata: " + Json.alerte(a) + "\n\n"
                            + ": ping\n\n",
                    sortie.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void retireLesClientsDeconnectes() {
        try (DiffuseurSse d = new DiffuseurSse()) {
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
}
