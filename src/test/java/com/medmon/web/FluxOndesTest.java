package com.medmon.web;

import com.medmon.modele.Onde;
import com.medmon.modele.TypeOnde;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class FluxOndesTest {
    private static final long T = 1766080000000L;
    private final FluxOndes flux = new FluxOndes(15, 2);

    private void recevoir(String patient, long debut) {
        flux.recevoir(new Onde("APP-101", patient, "101", TypeOnde.ECG, Instant.ofEpochMilli(debut), 8, new byte[32]));
    }

    private static int compter(ByteArrayOutputStream s, String motif) {
        return s.toString(StandardCharsets.UTF_8).split(motif, -1).length - 1;
    }

    @Test
    void unEcranNeRecoitQueLePatientOuvertAvecLesDernieresSecondes() throws Exception {
        try (flux) {
            for (int i = 0; i < 100; i++) recevoir("P1", T + i * 256L);
            recevoir("P2", T);
            var sortie = new ByteArrayOutputStream();
            var ecran = flux.inscrire("P1", sortie);
            recevoir("P1", T + 100 * 256L);
            recevoir("P2", T + 256);
            ecran.attendreVidage(2000);
            assertEquals(8000 / 256 + 1 + 1, compter(sortie, "event: onde"), "8 s gardées, puis le direct, sans l'autre patient");
            assertTrue(sortie.toString(StandardCharsets.UTF_8).endsWith("\"debut\":" + (T + 25600) + ",\"pas\":8,\"v\":\""
                    + "A".repeat(43) + "=\"}\n\n"));

            flux.retirer("P1", ecran);
            assertEquals(0, flux.ecrans());
            int avant = sortie.size();
            recevoir("P1", T + 101 * 256L);
            assertEquals(avant, sortie.size());
        }
    }

    @Test
    void uneHorlogeReculeeEffaceLAncienTrace() throws Exception {
        try (flux) {
            recevoir("P1", T + 5000);
            recevoir("P1", T);
            var sortie = new ByteArrayOutputStream();
            flux.inscrire("P1", sortie).attendreVidage(2000);
            assertEquals(1, compter(sortie, "event: onde"));
        }
    }

    @Test
    void unPatientPartiEstOublieSaufSiUnEcranLeRegarde() {
        try (flux) {
            recevoir("P1", T);
            recevoir("P2", T);
            flux.inscrire("P2", new ByteArrayOutputStream());
            flux.menage(Duration.ZERO);
            assertEquals(1, flux.patientsSuivis());
        }
    }

    @Test
    void nombreDEcransLimite() {
        try (flux) {
            assertNotNull(flux.inscrire("P1", new ByteArrayOutputStream()));
            assertNotNull(flux.inscrire("P1", new ByteArrayOutputStream()));
            assertNull(flux.inscrire("P1", new ByteArrayOutputStream()));
        }
    }
}
