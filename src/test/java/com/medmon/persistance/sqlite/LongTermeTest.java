package com.medmon.persistance.sqlite;

import com.medmon.modele.Alerte;
import com.medmon.modele.BilanParametre;
import com.medmon.modele.Gravite;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.GenerateurPatients;
import com.medmon.patients.MotifSortie;
import com.medmon.patients.Sejour;
import com.medmon.persistance.BilansSejours;
import com.medmon.persistance.BlocMesures;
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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE;
import static com.medmon.modele.TypeParametre.SATURATION_OXYGENE;
import static org.junit.jupiter.api.Assertions.*;

/** Blocs d'une minute, mesures gardées autour des alertes, détail des patients partis, bilans de séjour (ADR 0018). */
class LongTermeTest {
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

    /** FC chaque seconde et SpO2 toutes les 2 s, pendant {@code minutes} à partir de {@code debut}. */
    private void remplir(String patient, Instant debut, int minutes) {
        List<Mesure> lot = new ArrayList<>();
        for (int s = 0; s < minutes * 60; s++) {
            Instant t = debut.plusSeconds(s).plusMillis(237);   // pas aligné sur la seconde
            lot.add(new Mesure("APP-1", patient, "101", FREQUENCE_CARDIAQUE, 60 + (s % 60) + 0.04, t));
            if (s % 2 == 0) lot.add(new Mesure("APP-1", patient, "101", SATURATION_OXYGENE, 97.36, t));
        }
        mesures.enregistrerLot(lot);
    }

    private Conservation conservation(Instant maintenant, Duration apresSortie) {
        return new Conservation(mesures, new Conservation.Regles(Duration.ZERO, Duration.ZERO, 1000, 0, 0, apresSortie),
                Clock.fixed(maintenant, ZoneOffset.UTC));
    }

    @Test
    void lesBlocsRendentLesMesuresAuDixiemePres() {
        remplir("PAT-1", T0, 10);
        Instant pendant = T0.plusSeconds(90);
        assertEquals(90, mesures.historique("PAT-1", FREQUENCE_CARDIAQUE, T0, pendant).size(), "en attente : lisible");

        conservation(T0.plus(Duration.ofMinutes(20)), Duration.ZERO).executerUnTour();

        List<Mesure> h = mesures.historique("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(Duration.ofMinutes(10)));
        assertEquals(600, h.size());
        for (int s = 0; s < 600; s++) {
            Mesure m = h.get(s);
            assertEquals(60 + (s % 60), m.valeur(), 1e-9, "valeur au dixième près");
            assertEquals(T0.plusSeconds(s).plusMillis(200), m.horodatage(), "heure au dixième de seconde");
        }
        assertEquals(97.4, mesures.historique("PAT-1", SATURATION_OXYGENE, T0, T0.plusSeconds(10)).getFirst().valeur(), 1e-9);
        assertEquals(20, mesures.lignes(com.medmon.persistance.NiveauDetail.BRUTES), "un bloc par minute et par paramètre");
        // Les bornes de l'historique sont respectées à l'intérieur d'un bloc.
        assertEquals(10, mesures.historique("PAT-1", FREQUENCE_CARDIAQUE, T0.plusSeconds(120), T0.plusMillis(129_500)).size());
    }

    @Test
    void codecBloc() {
        var points = List.of(new BlocMesures.Point(T0.plusMillis(59_990), 37.25), new BlocMesures.Point(T0, -3.0),
                new BlocMesures.Point(T0.plusMillis(31_449), 3500));
        byte[] b = BlocMesures.encoder(T0, points);
        assertEquals(12, b.length, "4 octets par mesure");
        var d = BlocMesures.decoder(T0, b);
        assertEquals(T0.plusMillis(59_900), d.get(0).instant(), "reste dans la minute");
        assertEquals(37.3, d.get(0).valeur(), 1e-9);
        assertEquals(-3.0, d.get(1).valeur(), 1e-9);
        assertEquals(T0.plusMillis(31_400), d.get(2).instant());
        assertEquals(3276.7, d.get(2).valeur(), 1e-9, "borné à ce qu'un bloc peut garder");
    }

    @Test
    void lesMesuresAutourDUneAlerteSontGardeesAVie() {
        remplir("PAT-1", T0, 30);
        remplir("PAT-2", T0, 30);
        Alerte a = fabrique.alertes().ouvrir(new Alerte(null, "PAT-1", "101", FREQUENCE_CARDIAQUE, NiveauAlerte.HAUTE,
                Gravite.CRITIQUE, 150, T0.plus(Duration.ofMinutes(10)), null));
        Alerte recente = fabrique.alertes().ouvrir(new Alerte(null, "PAT-1", "101", FREQUENCE_CARDIAQUE, NiveauAlerte.HAUTE,
                Gravite.CRITIQUE, 150, T0.plus(Duration.ofMinutes(28)), null));

        conservation(T0.plus(Duration.ofMinutes(32)), Duration.ZERO).executerUnTour();

        List<Mesure> c = mesures.contexte(a.id());
        assertFalse(c.isEmpty());
        assertTrue(c.stream().anyMatch(m -> m.type() == SATURATION_OXYGENE), "tous les paramètres du patient");
        Instant de = a.debut().minus(Duration.ofMinutes(5)), a2 = a.debut().plus(Duration.ofMinutes(5));
        long fcAutour = c.stream().filter(m -> m.type() == FREQUENCE_CARDIAQUE
                && !m.horodatage().isBefore(de) && !m.horodatage().isAfter(a2)).count();
        assertEquals(600, fcAutour, "5 min avant et 5 min après");
        assertTrue(mesures.contexte(recente.id()).isEmpty(), "les 5 min après ne sont pas encore là : attendre");

        // Le détail disparaît (budget, sortie...) : le contexte reste ; un tour de plus ne le copie pas deux fois.
        mesures.purgerMesures(T0.plus(Duration.ofHours(1)), 100_000);
        conservation(T0.plus(Duration.ofMinutes(33)), Duration.ZERO).executerUnTour();
        assertEquals(c.size(), mesures.contexte(a.id()).size());
    }

    @Test
    void uneAlerteSansMesureAutourNEstPasRecopieeAChaqueTour() {
        Alerte a = fabrique.alertes().ouvrir(new Alerte(null, "PAT-9", "109", FREQUENCE_CARDIAQUE, NiveauAlerte.SIGNAL_PERDU,
                Gravite.CRITIQUE, 0, T0, null));
        Conservation c = conservation(T0.plus(Duration.ofMinutes(30)), Duration.ZERO);
        c.executerUnTour();
        c.executerUnTour();
        assertEquals(1, c.totalContextes());
        assertTrue(mesures.contexte(a.id()).isEmpty());
    }

    private Sejour sejour(String id, String ipp, Instant admission, Instant sortie) {
        var ad = new GenerateurPatients(3).suivante(LocalDate.of(2026, 12, 18));
        var p = ad.patient();
        var patient = new com.medmon.patients.Patient(ipp, p.nom(), p.prenom(), p.sexe(), p.dateNaissance(), p.nir(),
                p.groupeSanguin(), p.tailleCm(), p.poidsKg(), p.telephone(), p.adresse(), p.codePostal(), p.ville(),
                p.allergies(), p.antecedents(), p.traitement(), p.medecinTraitant(), p.personnePrevenir(),
                p.lienPrevenir(), p.telephonePrevenir());
        Sejour s = new Sejour(id, patient, "USC", "101", "A", "APP-1", "BPCO", ad.motif(), ad.medecin(), ad.modeEntree(),
                admission, admission.plus(Duration.ofDays(3)), null, null);
        fabrique.sejours().enregistrer(s);
        if (sortie != null) fabrique.sejours().cloturer(id, sortie, MotifSortie.RETOUR_DOMICILE);
        return s;
    }

    @Test
    void leDetailDUnPatientPartiDepuisPlusDe48hDisparaitLeResteDemeure() {
        remplir("PARTI", T0, 10);
        remplir("PRESENT", T0, 10);
        remplir("RECENT", T0, 10);
        remplir("INCONNU", T0, 10);
        sejour("S1", "PARTI", T0, T0.plus(Duration.ofMinutes(10)));
        sejour("S2", "PRESENT", T0, null);
        Instant maintenant = T0.plus(Duration.ofHours(60));
        sejour("S3", "RECENT", T0, maintenant.minus(Duration.ofHours(2)));
        conservation(T0.plus(Duration.ofMinutes(15)), Duration.ZERO).executerUnTour();   // range en blocs

        Conservation c = conservation(maintenant, Duration.ofHours(48));
        c.executerUnTour();

        assertTrue(mesures.historique("PARTI", FREQUENCE_CARDIAQUE, T0, maintenant).isEmpty());
        assertTrue(mesures.historique("INCONNU", FREQUENCE_CARDIAQUE, T0, maintenant).isEmpty(), "jamais admis = parti");
        assertEquals(600, mesures.historique("PRESENT", FREQUENCE_CARDIAQUE, T0, maintenant).size());
        assertEquals(600, mesures.historique("RECENT", FREQUENCE_CARDIAQUE, T0, maintenant).size(), "sorti il y a 2 h");
        assertEquals(10, mesures.tendance("PARTI", FREQUENCE_CARDIAQUE, T0, maintenant).size(), "le résumé reste");
        assertEquals(40, c.totalPartisSupprimes(), "2 patients × 2 paramètres × 10 minutes");
    }

    @Test
    void bilanDeSejourAvecUnPasAdapteALaDuree() {
        remplir("PAT-1", T0, 120);
        Sejour s = sejour("S1", "PAT-1", T0, T0.plus(Duration.ofHours(2)));
        sejour("S-VIDE", "PAT-2", T0, T0.plus(Duration.ofHours(1)));
        Instant maintenant = T0.plus(Duration.ofHours(3));
        conservation(maintenant, Duration.ZERO).executerUnTour();

        BilansSejours bilans = new BilansSejours(mesures, fabrique.sejours(), Clock.fixed(maintenant, ZoneOffset.UTC));
        assertEquals(2, bilans.executerUnTour());
        assertEquals(0, bilans.executerUnTour(), "ni recalcul, ni séjour vide repris");

        List<BilanParametre> b = mesures.bilan("S1");
        assertEquals(List.of(FREQUENCE_CARDIAQUE, SATURATION_OXYGENE), b.stream().map(BilanParametre::type).toList());
        BilanParametre fc = b.getFirst();
        assertEquals(60, fc.pasSecondes(), "2 h / 200 points → 1 min");
        assertEquals(120, fc.points().size());
        assertEquals(60, fc.minimum(), 1e-9);
        assertEquals(119, fc.maximum(), 1e-9);
        assertEquals(89.5, fc.moyenne(), 0.05);
        assertEquals(7200, fc.nombre());
        assertTrue(mesures.bilan("S-VIDE").isEmpty());
        assertEquals(s.admission(), fc.debut());
    }

    @Test
    void lePasGrandiAvecLaDureeDuSejour() {
        assertEquals(60, BilansSejours.pas(Duration.ofHours(2)));
        assertEquals(600, BilansSejours.pas(Duration.ofDays(1)), "1 jour : un point toutes les 10 min");
        assertEquals(3600, BilansSejours.pas(Duration.ofDays(7)), "1 semaine : un point par heure");
        assertEquals(21600, BilansSejours.pas(Duration.ofDays(30)), "1 mois : un point toutes les 6 h");
    }

    @Test
    void codecDesPointsDUnBilan() {
        var pts = new ArrayList<BilanParametre.Point>();
        pts.add(new BilanParametre.Point(60, 119, 89.5));
        pts.add(null);
        assertEquals(pts, BilansSejours.decoderPoints(BilansSejours.encoderPoints(pts)));
    }
}
