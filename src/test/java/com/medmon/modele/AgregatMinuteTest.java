package com.medmon.modele;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AgregatMinuteTest {
    private static final Instant T = Instant.parse("2026-12-21T10:00:00Z");

    private static AgregatMinute a(int minute, double min, double max, double moyenne, int n) {
        return new AgregatMinute("P", TypeParametre.SATURATION_OXYGENE, T.plusSeconds(60L * minute), min, max, moyenne, n);
    }

    @Test
    void regroupementGardeLesExtremesEtPondereLaMoyenne() {
        // Une chute à 80 pendant une minute ne disparaît pas dans un point de 5 minutes.
        var r = AgregatMinute.regrouper(List.of(a(0, 96, 98, 97, 60), a(3, 80, 97, 91, 30), a(5, 95, 99, 97, 60)), Duration.ofMinutes(5));
        assertEquals(2, r.size());
        assertEquals(80, r.get(0).minimum());
        assertEquals(98, r.get(0).maximum());
        assertEquals(95, r.get(0).moyenne(), 1e-9);
        assertEquals(90, r.get(0).nombre());
        assertEquals(T.plusSeconds(300), r.get(1).minute());
    }

    @Test
    void pasDUneMinuteRendLaListeTelleQuelle() {
        var l = List.of(a(0, 1, 2, 1.5, 2));
        assertSame(l, AgregatMinute.regrouper(l, Duration.ofMinutes(1)));
    }
}
