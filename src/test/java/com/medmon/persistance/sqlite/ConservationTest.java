package com.medmon.persistance.sqlite;

import com.medmon.modele.AgregatMinute;
import com.medmon.modele.Mesure;
import com.medmon.persistance.Conservation;
import com.medmon.persistance.MesureRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE;
import static com.medmon.modele.TypeParametre.SATURATION_OXYGENE;
import static org.junit.jupiter.api.Assertions.*;

/** Résumé par minute puis purge des mesures brutes (ADR 0014), sur un fichier SQLite temporaire. */
class ConservationTest {
    private static final Instant T0 = Instant.parse("2026-12-18T10:00:00Z");

    @TempDir
    Path dossier;

    private SqliteFabrique fabrique;
    private MesureRepository mesures;

    @BeforeEach
    void ouvrir() {
        fabrique = new SqliteFabrique("jdbc:sqlite:" + dossier.resolve("test.db"), 4, 10_000);
        fabrique.initialiserSchema();
        mesures = fabrique.mesures();
    }

    @AfterEach
    void fermer() { fabrique.close(); }

    /** Une mesure de FC par seconde pendant {@code minutes} minutes à partir de T0 ; valeur = 60 + seconde. */
    private void remplir(String patient, int minutes) {
        List<Mesure> lot = new ArrayList<>();
        for (int s = 0; s < minutes * 60; s++) {
            lot.add(new Mesure("APP-" + patient, patient, "101", FREQUENCE_CARDIAQUE, 60 + (s % 60), T0.plusSeconds(s)));
        }
        mesures.enregistrerLot(lot);
    }

    private static Clock a(Instant t) { return Clock.fixed(t, ZoneOffset.UTC); }

    private static Conservation conservation(MesureRepository m, Duration brutes, Duration agregats, int lot, Instant maintenant) {
        return new Conservation(m, new Conservation.Regles(brutes, agregats, lot), a(maintenant));
    }

    @Test
    void resumeChaqueMinuteAvecMinMaxMoyenneNombre() {
        remplir("PAT-1", 5);
        // Maintenant = T0 + 10 min : les 5 minutes de mesures sont terminées depuis plus de la marge.
        Conservation c = conservation(mesures, Duration.ofHours(1), Duration.ZERO, 1000, T0.plus(Duration.ofMinutes(10)));

        Conservation.Bilan bilan = c.executerUnTour();

        assertEquals(5, bilan.agregatsCrees());
        assertEquals(0, bilan.mesuresSupprimees(), "mesures encore dans la fenêtre d'une heure");
        List<AgregatMinute> t = mesures.tendance("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(Duration.ofHours(1)));
        assertEquals(5, t.size());
        AgregatMinute premiere = t.getFirst();
        assertEquals(T0, premiere.minute());
        assertEquals(60, premiere.minimum());
        assertEquals(119, premiere.maximum());
        assertEquals(89.5, premiere.moyenne(), 1e-9);
        assertEquals(60, premiere.nombre());
        assertTrue(mesures.tendance("PAT-1", SATURATION_OXYGENE, T0, T0.plus(Duration.ofHours(1))).isEmpty());
    }

    @Test
    void unPicBrefResteVisibleDansLeMinimum() {
        // Une désaturation de 5 s dans une minute à 97 % : la moyenne la cache presque, le minimum non.
        List<Mesure> lot = new ArrayList<>();
        for (int s = 0; s < 60; s++) {
            double v = s >= 20 && s < 25 ? 84 : 97;
            lot.add(new Mesure("APP-1", "PAT-1", "101", SATURATION_OXYGENE, v, T0.plusSeconds(s)));
        }
        mesures.enregistrerLot(lot);
        conservation(mesures, Duration.ofHours(1), Duration.ZERO, 1000, T0.plus(Duration.ofMinutes(5))).executerUnTour();

        AgregatMinute a = mesures.tendance("PAT-1", SATURATION_OXYGENE, T0, T0.plusSeconds(60)).getFirst();
        assertEquals(84, a.minimum());
        assertTrue(a.moyenne() > 95, "la moyenne seule masquerait l'épisode");
    }

    @Test
    void neResumePasLaMinuteEnCoursNiCelleQuiPeutEncoreRecevoirDesMesures() {
        remplir("PAT-1", 5);
        // Maintenant = T0 + 4 min 30 : seules les minutes finies avant T0 + 2 min 30 (marge 2 min) sont résumées.
        Conservation c = conservation(mesures, Duration.ofHours(1), Duration.ZERO, 1000,
                T0.plus(Duration.ofMinutes(4)).plusSeconds(30));
        assertEquals(2, c.executerUnTour().agregatsCrees());
        // Un tour plus tard, il reprend là où il s'était arrêté, sans doublon.
        Conservation suite = conservation(mesures, Duration.ofHours(1), Duration.ZERO, 1000, T0.plus(Duration.ofMinutes(20)));
        assertEquals(3, suite.executerUnTour().agregatsCrees());
        assertEquals(5, mesures.tendance("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(Duration.ofHours(1))).size());
    }

    @Test
    void purgeLesMesuresBrutesAnciennesParLotsEtGardeLesResumes() {
        remplir("PAT-1", 30);   // 1800 mesures
        remplir("PAT-2", 30);
        // Conservation des brutes : 1 h ; maintenant = T0 + 1 h 20 → les 20 premières minutes sont purgées.
        Conservation c = conservation(mesures, Duration.ofHours(1), Duration.ZERO, 250, T0.plus(Duration.ofMinutes(80)));

        Conservation.Bilan bilan = c.executerUnTour();

        assertEquals(60, bilan.agregatsCrees());
        assertEquals(2 * 20, bilan.mesuresSupprimees(), "20 blocs d'une minute par patient");
        assertEquals(10 * 60, mesures.historique("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(Duration.ofHours(2))).size());
        assertEquals(30, mesures.tendance("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(Duration.ofHours(2))).size(),
                "les résumés des minutes purgées restent");
    }

    @Test
    void nePurgeJamaisUneMinuteQuiNAPasEteResumee() {
        remplir("PAT-1", 10);
        // Agrégation en panne : la purge ne doit rien supprimer, même si les mesures dépassent la durée.
        MesureRepository enPanne = new MesureRepositoryDelegue(mesures) {
            @Override public int agreger(Instant depuis, Instant jusqua) { throw new IllegalStateException("panne"); }
        };
        Conservation c = conservation(enPanne, Duration.ofMinutes(5), Duration.ZERO, 1000, T0.plus(Duration.ofHours(2)));
        assertThrows(IllegalStateException.class, c::executerUnTour);
        assertEquals(1, c.echecs());
        assertEquals(600, mesures.historique("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(Duration.ofHours(2))).size());
    }

    @Test
    void purgeLesResumesAuDelaDeLeurDuree() {
        remplir("PAT-1", 10);
        conservation(mesures, Duration.ofHours(1), Duration.ZERO, 1000, T0.plus(Duration.ofMinutes(15))).executerUnTour();
        // 2 jours plus tard, avec 1 jour de conservation des résumés : tout est parti.
        Conservation.Bilan bilan = conservation(mesures, Duration.ofHours(1), Duration.ofDays(1), 3,
                T0.plus(Duration.ofDays(2))).executerUnTour();
        assertEquals(10, bilan.agregatsSupprimes());
        assertEquals(10, bilan.mesuresSupprimees(), "10 blocs d'une minute");
        assertTrue(mesures.tendance("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(Duration.ofDays(3))).isEmpty());
    }

    // ------------------------------------------------------------------ budgets de place (ADR 0016)

    private static Conservation avecBudgets(MesureRepository m, long limiteBrutes, long limiteTotale, Instant maintenant) {
        return new Conservation(m, new Conservation.Regles(Duration.ofHours(24), Duration.ZERO, 200, limiteBrutes,
                limiteTotale), a(maintenant));
    }

    private long octets(com.medmon.persistance.NiveauDetail n) {
        return mesures.lignes(n) * mesures.octetsParLigne(n);
    }

    @Test
    void auDelaDuBudgetDesBrutesLesPlusAnciennesPartentEtLeurResumeReste() {
        remplir("PAT-1", 60);   // 120 blocs d'une minute × 141 octets ≈ 17 ko
        remplir("PAT-2", 60);
        long limite = 10 * 1024;
        Conservation c = avecBudgets(mesures, limite, 0, T0.plus(Duration.ofMinutes(63)));

        Conservation.Bilan bilan = c.executerUnTour();

        long restant = octets(com.medmon.persistance.NiveauDetail.BRUTES);
        assertTrue(restant <= limite, "brutes ramenées sous le budget : " + restant);
        assertTrue(restant >= limite / 2, "pas plus que nécessaire : " + restant);
        assertTrue(bilan.mesuresSupprimees() > 0);
        assertEquals(60, mesures.tendance("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(Duration.ofHours(2))).size(),
                "toutes les minutes restent résumées");
        // Ce sont les plus anciennes qui sont parties : la dernière minute est intacte.
        assertEquals(60, mesures.historique("PAT-1", FREQUENCE_CARDIAQUE, T0.plus(Duration.ofMinutes(59)),
                T0.plus(Duration.ofMinutes(59)).plusSeconds(59)).size());
        assertTrue(mesures.historique("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plusSeconds(59)).isEmpty());
    }

    @Test
    void sousLeBudgetRienNEstSupprime() {
        remplir("PAT-1", 30);
        Conservation.Bilan bilan = avecBudgets(mesures, 1024 * 1024, 2 * 1024 * 1024, T0.plus(Duration.ofMinutes(33)))
                .executerUnTour();
        assertEquals(0, bilan.mesuresSupprimees());
        assertEquals(0, bilan.agregatsSupprimes());
        assertEquals(1800, mesures.historique("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(Duration.ofHours(1))).size());
    }

    @Test
    void auDelaDuBudgetTotalLesMinutesPartentEtLHeureResteAvecLesBonsChiffres() {
        remplir("PAT-1", 120);   // 2 h : l'heure 10:00 est complète et résumée
        Conservation premierTour = avecBudgets(mesures, 0, 0, T0.plus(Duration.ofMinutes(123)));
        Conservation.Bilan b1 = premierTour.executerUnTour();
        assertEquals(120, b1.agregatsCrees());
        assertEquals(2, b1.agregatsHeureCrees(), "10:00 et 11:00 (11:00 se termine à 12:00, avant le curseur)");

        // Budget total juste au-dessus des brutes : il faut sacrifier les résumés par minute anciens.
        long brutes = octets(com.medmon.persistance.NiveauDetail.BRUTES);
        Conservation c = avecBudgets(mesures, 0, brutes + 1000, T0.plus(Duration.ofMinutes(124)));
        Conservation.Bilan bilan = c.executerUnTour();

        assertTrue(bilan.agregatsSupprimes() > 0);
        List<AgregatMinute> heures = mesures.tendanceHoraire("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(Duration.ofHours(3)));
        assertFalse(heures.isEmpty(), "le résumé horaire reste quand les minutes partent");
        AgregatMinute h = heures.getFirst();
        assertEquals(T0, h.minute());
        assertEquals(60, h.minimum());
        assertEquals(119, h.maximum());
        assertEquals(89.5, h.moyenne(), 1e-3);
        assertEquals(3600, h.nombre());
    }

    @Test
    void lesBrutesSeulesNeDepassentPasLeBudgetTotal() {
        remplir("PAT-1", 60);
        long limite = 50 * 1024;
        avecBudgets(mesures, 0, limite, T0.plus(Duration.ofMinutes(63))).executerUnTour();
        long total = octets(com.medmon.persistance.NiveauDetail.BRUTES) + octets(com.medmon.persistance.NiveauDetail.MINUTE)
                + octets(com.medmon.persistance.NiveauDetail.HEURE);
        assertTrue(total <= limite, "total " + total + " > " + limite);
    }

    @Test
    void tailleLisible() {
        assertEquals(1024L * 1024 * 1024, com.medmon.persistance.Octets.lire("1Go"));
        assertEquals(512L * 1024 * 1024, com.medmon.persistance.Octets.lire("512 Mo"));
        assertEquals((long) (1.5 * 1024 * 1024 * 1024), com.medmon.persistance.Octets.lire("1,5Go"));
        assertEquals(2048, com.medmon.persistance.Octets.lire("2048"));
        assertEquals(0, com.medmon.persistance.Octets.lire("0"));
        assertThrows(IllegalArgumentException.class, () -> com.medmon.persistance.Octets.lire("beaucoup"));
        assertEquals("1,0 Go", com.medmon.persistance.Octets.lisible(1024L * 1024 * 1024));
    }

    @Test
    void reglesIncoherentesRefusees() {
        assertThrows(IllegalArgumentException.class,
                () -> new Conservation.Regles(Duration.ofHours(1), Duration.ZERO, 10, 2048, 1024));
        assertThrows(IllegalArgumentException.class, () -> new Conservation.Regles(Duration.ofMinutes(1), Duration.ZERO, 10));
        assertThrows(IllegalArgumentException.class, () -> new Conservation.Regles(Duration.ofHours(48), Duration.ofDays(1), 10));
        assertThrows(IllegalArgumentException.class, () -> new Conservation.Regles(Duration.ofHours(1), Duration.ZERO, 0));
    }

    /** Délègue tout au vrai repository ; les tests surchargent une méthode pour simuler une panne. */
    private static class MesureRepositoryDelegue implements MesureRepository {
        private final MesureRepository d;
        MesureRepositoryDelegue(MesureRepository d) { this.d = d; }
        @Override public void enregistrer(Mesure m) { d.enregistrer(m); }
        @Override public List<Mesure> historique(String p, com.medmon.modele.TypeParametre t, Instant a, Instant b) { return d.historique(p, t, a, b); }
        @Override public Instant premiereMesure() { return d.premiereMesure(); }
        @Override public Instant dernierAgregat() { return d.dernierAgregat(); }
        @Override public int agreger(Instant a, Instant b) { return d.agreger(a, b); }
        @Override public int purgerMesures(Instant a, int n) { return d.purgerMesures(a, n); }
        @Override public int purgerAgregats(Instant a, int n) { return d.purgerAgregats(a, n); }
        @Override public Instant dernierAgregatHeure() { return d.dernierAgregatHeure(); }
        @Override public Instant plusAncien(com.medmon.persistance.NiveauDetail n) { return d.plusAncien(n); }
        @Override public int agregerHeures(Instant a, Instant b) { return d.agregerHeures(a, b); }
        @Override public int purgerAgregatsHeure(Instant a, int n) { return d.purgerAgregatsHeure(a, n); }
        @Override public long lignes(com.medmon.persistance.NiveauDetail n) { return d.lignes(n); }
        @Override public long octetsParLigne(com.medmon.persistance.NiveauDetail n) { return d.octetsParLigne(n); }
    }
}
