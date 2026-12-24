package com.medmon.persistance;

import com.medmon.modele.AgregatMinute;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Patient;
import com.medmon.patients.Sejour;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE;
import static org.junit.jupiter.api.Assertions.*;

/** Bilan d'un patient encore présent : résumés par minute, puis détail des minutes pas encore résumées. */
class BilanProvisoireTest {
    private static final Instant T = Instant.parse("2026-12-21T10:00:00Z");
    private static final Sejour SEJOUR = new Sejour("S1-1", new Patient("800000001", "Martin", "Anne", "F", LocalDate.of(1950, 3, 2),
            "", "A+", 165, 60, "", "", "", "", "", "", "", "", "", "", ""), "USC", "104", "A", "APP-104", "BPCO", "BPCO", "Dr Roux",
            "Urgences", T.minusSeconds(5 * 86400), null, null, null);

    @Test
    void reunitResumesEtDetailSansCompterDeuxFoisEtCommenceALaPremiereMesure() {
        MesureRepository depot = new MesureRepository() {
            @Override public void enregistrer(Mesure m) { }
            @Override public List<Mesure> historique(String p, TypeParametre t, Instant de, Instant a) {
                if (t != FREQUENCE_CARDIAQUE) return List.of();
                // Le détail couvre aussi les minutes résumées : elles ne doivent pas être relues.
                return java.util.stream.IntStream.range(0, 600).mapToObj(i -> new Mesure("APP-104", p, "104", t, i < 480 ? 80 : 120, T.plusSeconds(i)))
                        .filter(m -> !m.horodatage().isBefore(de) && !m.horodatage().isAfter(a)).toList();
            }
            @Override public List<AgregatMinute> tendance(String p, TypeParametre t, Instant de, Instant a) {
                if (t != FREQUENCE_CARDIAQUE) return List.of();
                return java.util.stream.IntStream.range(0, 8).mapToObj(i -> new AgregatMinute(p, t, T.plusSeconds(60L * i), 80, 80, 80, 60)).toList();
            }
        };
        var bilan = new BilansSejours(depot, sejours(), Clock.fixed(T, ZoneOffset.UTC)).provisoire(SEJOUR, T.plusSeconds(600));
        assertEquals(1, bilan.size());
        var b = bilan.getFirst();
        assertEquals(600, b.nombre());
        assertEquals(88, b.moyenne(), 0.05);
        assertEquals(120, b.maximum());
        assertEquals(T, b.debut(), "pas cinq jours vides avant la première mesure");
        assertEquals(10, b.points().size());
        assertFalse(b.points().contains(null));
    }

    private static SejourRepository sejours() { return new com.medmon.persistance.memoire.MemoireFabrique().sejours(); }
}
