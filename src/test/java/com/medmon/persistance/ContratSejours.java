package com.medmon.persistance;

import com.medmon.patients.GenerateurPatients;
import com.medmon.patients.MotifSortie;
import com.medmon.patients.Pathologie;
import com.medmon.patients.Sejour;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Garanties communes à toutes les implémentations de {@link SejourRepository} (SQLite, PostgreSQL, mémoire). */
public final class ContratSejours {
    private ContratSejours() {}

    public static void verifier(SejourRepository depot) {
        Instant t = Instant.parse("2027-01-07T08:00:00Z");
        var ad = new GenerateurPatients(5).suivante(LocalDate.of(2027, 1, 7));
        String id = "S-" + System.nanoTime();
        Sejour s = new Sejour(id, ad.patient(), "USC", "104", "A", "APP-104", Pathologie.BPCO.name(), ad.motif(),
                ad.medecin(), ad.modeEntree(), t, t.plus(5, ChronoUnit.DAYS), null, null);

        assertTrue(depot.enregistrer(s));
        assertTrue(depot.enregistrer(s.avecAppareil("APP-120")), "mise à jour d'un séjour en cours");
        Sejour lu = depot.parId(id).orElseThrow();
        assertEquals("APP-120", lu.appareilId());
        assertEquals(s.patient(), lu.patient(), "identité complète conservée");
        assertTrue(depot.enCours().stream().anyMatch(x -> x.id().equals(id)));

        assertTrue(depot.noterMouvement(s, t.plusSeconds(9)));
        assertFalse(depot.noterMouvement(s, t.plusSeconds(60)), "message rejoué : pas de nouveau mouvement");
        assertTrue(depot.noterMouvement(s.vers("REA", "201", "B", "APP-201"), t.plusSeconds(1800)));
        assertTrue(depot.noterMouvement(s, t.plusSeconds(2400)), "retour au premier lit");
        var parcours = depot.mouvements(id);
        assertEquals(java.util.List.of("104", "201", "104"), parcours.stream().map(m -> m.chambre()).toList());
        assertEquals(t, parcours.get(0).debut(), "le premier mouvement commence à l'admission");
        assertEquals(t.plusSeconds(1800), parcours.get(1).debut());

        assertTrue(depot.noterMouvement(s.vers("REA", "202", "B", "APP-201"), t.plusSeconds(3000)));
        assertEquals(java.util.List.of("202"), depot.dernieresPlacesDesAppareils().stream()
                .filter(m -> "APP-201".equals(m.appareilId())).map(m -> m.chambre()).toList(), "une seule place par appareil, la dernière");

        assertTrue(depot.cloturer(id, t.plusSeconds(3600), MotifSortie.TRANSFERT_SSR));
        assertFalse(depot.cloturer(id, t.plusSeconds(7200), MotifSortie.DECES), "la première sortie fait foi");
        assertFalse(depot.enregistrer(s), "un séjour clos n'est jamais rouvert");
        Sejour clos = depot.parId(id).orElseThrow();
        assertEquals(MotifSortie.TRANSFERT_SSR, clos.motifSortie());
        assertEquals(t.plusSeconds(3600), clos.sortie());
        assertTrue(depot.enCours().stream().noneMatch(x -> x.id().equals(id)));
        assertFalse(depot.cloturer("inconnu", t, MotifSortie.DECES));
    }
}
