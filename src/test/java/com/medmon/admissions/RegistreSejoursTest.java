package com.medmon.admissions;

import com.medmon.config.Configuration;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.GenerateurPatients;
import com.medmon.patients.MotifSortie;
import com.medmon.patients.Pathologie;
import com.medmon.patients.Sejour;
import com.medmon.persistance.memoire.MemoireFabrique;
import com.medmon.reception.ControlesMesures;
import com.medmon.diffusion.DiffuseurEvenements;
import com.medmon.traitement.MoteurAlertes;
import com.medmon.traitement.PipelineTraitement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Cycle de vie d'un séjour côté poste : admission, sortie, recensement, lit réattribué (ADR 0017). */
class RegistreSejoursTest {
    private static final TypeParametre FC = TypeParametre.FREQUENCE_CARDIAQUE;
    private static final Instant T0 = Instant.parse("2027-01-07T08:00:00Z");

    /** Horloge réglable à la main. */
    static final class Horloge extends Clock {
        Instant t = T0;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return t; }
    }

    private final Horloge horloge = new Horloge();
    private final GenerateurPatients generateur = new GenerateurPatients(42);
    private final List<String> publies = new ArrayList<>();
    private MemoireFabrique base;
    private MoteurAlertes moteur;
    private PipelineTraitement pipeline;
    private ControlesMesures.Attaches attaches;
    private RegistreSejours registre;

    @BeforeEach
    void preparer() {
        Configuration config = Configuration.charger(null);
        base = new MemoireFabrique();
        moteur = new MoteurAlertes(config.seuils(), config.reglesAlerte());
        pipeline = new PipelineTraitement(moteur, base.mesures(), base.alertes(), new DiffuseurEvenements() {
            @Override public void publierMesure(Mesure m) { }
            @Override public void publierAlerte(Alerte a) { }
        });
        attaches = new ControlesMesures.Attaches();
        registre = new RegistreSejours(base.sejours(), base.reglagesSeuils(), moteur, pipeline, attaches, base.traces(), horloge);
        registre.definirPublication((nom, json) -> publies.add(nom));
        pipeline.definirSignalAttendu(registre::signalAttendu);
    }

    private Sejour sejour(String id, String chambre, String appareil, Pathologie p) {
        var ad = generateur.suivante(LocalDate.of(2027, 1, 7));
        return new Sejour(id, ad.patient(), "USC", chambre, "A", appareil, p.name(), ad.motif(), ad.medecin(),
                ad.modeEntree(), horloge.instant(), horloge.instant().plusSeconds(5 * 86_400), null, null);
    }

    private void mesures(Sejour s, double valeur, int secondes) {
        for (int i = 0; i < secondes; i++) {
            pipeline.consommer(new Mesure(s.appareilId(), s.patient().ipp(), s.chambre(), FC, valeur,
                    horloge.instant().plusSeconds(i)));
        }
    }

    private long alertesDe(Sejour s) {
        return moteur.alertesActives().stream().filter(a -> a.patientId().equals(s.patient().ipp())).count();
    }

    @Test
    void lesSeuilsSuiventLaPathologie() {
        Sejour fa = sejour("S-1", "101", "APP-101", Pathologie.FIBRILLATION_ATRIALE);
        Sejour autre = sejour("S-2", "102", "APP-102", Pathologie.AUTRE);
        assertTrue(registre.admettre(fa));
        assertTrue(registre.admettre(autre));

        assertEquals(120, moteur.seuilsPour(fa.patient().ipp()).get(FC).max(), "FA : tachycardie tolérée jusqu'à 120");
        assertEquals(100, moteur.seuilsPour(autre.patient().ipp()).get(FC).max());
        mesures(fa, 110, 30);
        mesures(autre, 110, 30);
        assertEquals(0, alertesDe(fa), "110/min chez un patient en FA : attendu, pas d'alarme");
        assertEquals(1, alertesDe(autre));
        assertEquals(List.of("sejour", "sejour"), publies);
    }

    @Test
    void laSortieFermeLesAlertesEtNeDeclenchePasDePerteDeSignal() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        registre.admettre(s);
        mesures(s, 150, 30);
        assertEquals(1, alertesDe(s));

        assertTrue(registre.sortir("S-1", MotifSortie.RETOUR_DOMICILE, horloge.instant().plusSeconds(60)));
        assertEquals(0, alertesDe(s), "le patient parti n'a plus d'alarme ouverte");
        assertFalse(registre.signalAttendu(s.patient().ipp()));
        assertEquals(0, pipeline.verifierSignaux(Instant.now().plusSeconds(3600)), "pas de SIGNAL_PERDU après la sortie");
        assertTrue(registre.enCours().isEmpty());
        assertFalse(base.sejours().parId("S-1").orElseThrow().enCours());
        assertFalse(registre.sortir("S-1", MotifSortie.RETOUR_DOMICILE, horloge.instant()), "sortie rejouée : ignorée");
        assertFalse(registre.admettre(s), "admission rejouée d'un séjour clos : ignorée");

        horloge.t = horloge.t.plus(RegistreSejours.OUBLI_SORTIS).plusSeconds(120);
        assertTrue(registre.signalAttendu(s.patient().ipp()), "24 h après, c'est un inconnu ordinaire");
    }

    @Test
    void lAppareilNeParlePlusQuePourLePatientAdmis() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        registre.admettre(s);
        assertTrue(attaches.coherente(new Mesure("APP-101", s.patient().ipp(), "101", FC, 70, T0)));
        assertFalse(attaches.coherente(new Mesure("APP-101", "IPP-INTRUS", "101", FC, 70, T0)));
        registre.sortir("S-1", MotifSortie.TRANSFERT_SERVICE, T0);
        assertTrue(attaches.coherente(new Mesure("APP-101", "SUIVANT", "101", FC, 70, T0)), "appareil libéré à la sortie");
    }

    @Test
    void unNouveauPatientDansUnLitOccupeClotLAncienSejour() {
        Sejour ancien = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        Sejour nouveau = sejour("S-2", "101", "APP-101", Pathologie.BPCO);
        registre.admettre(ancien);
        registre.admettre(nouveau);
        assertEquals(List.of("S-2"), registre.enCours().stream().map(Sejour::id).toList());
        assertEquals(MotifSortie.SORTIE_NON_TRANSMISE, base.sejours().parId("S-1").orElseThrow().motifSortie());
    }

    @Test
    void leRecensementClotLesSejoursAbsents() {
        Sejour a = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        Sejour b = sejour("S-2", "102", "APP-102", Pathologie.SEPSIS);
        registre.admettre(a);
        registre.admettre(b);
        registre.recevoir(new com.medmon.patients.CodecAdmission.Recensement(true, "USC"));
        registre.admettre(b);
        registre.recevoir(new com.medmon.patients.CodecAdmission.Recensement(false, "USC"));
        assertEquals(List.of("S-2"), registre.enCours().stream().map(Sejour::id).toList());

        // Fin de recensement sans début (message perdu) : on ne déduit rien.
        registre.recevoir(new com.medmon.patients.CodecAdmission.Recensement(false, "USC"));
        assertEquals(1, registre.enCours().size());
    }

    @Test
    void auRedemarrageLesSejoursEnCoursSontRecharges() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.FIBRILLATION_ATRIALE);
        registre.admettre(s);
        MoteurAlertes neuf = new MoteurAlertes(moteur.seuils(), moteur.regles());
        RegistreSejours apres = new RegistreSejours(base.sejours(), base.reglagesSeuils(), neuf, pipeline, attaches, base.traces(), horloge);
        assertEquals(1, apres.charger());
        assertEquals(120, neuf.seuilsPour(s.patient().ipp()).get(FC).max());
    }

    @Test
    void lesSeuilsReglesALaMainPassentAvantLaPathologieEtSurvivent() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        String ipp = s.patient().ipp();
        registre.admettre(s);
        registre.reglerSeuil(ipp, new Seuil(FC, 50, 130, 40, 160), "medecin");
        mesures(s, 120, 30);
        assertEquals(0, alertesDe(s), "120/min : dans la plage réglée");
        assertEquals(List.of("sejour", "sejour"), publies, "les écrans reçoivent le nouveau seuil");
        assertTrue(registre.json().contains("\"FREQUENCE_CARDIAQUE\":{\"par\":\"medecin\""));

        registre.admettre(s);
        assertEquals(130, moteur.seuilsPour(ipp).get(FC).max(), "un message du SIH n'efface pas le réglage");
        MoteurAlertes neuf = new MoteurAlertes(moteur.seuils(), moteur.regles());
        new RegistreSejours(base.sejours(), base.reglagesSeuils(), neuf, pipeline, attaches, base.traces(), horloge).charger();
        assertEquals(130, neuf.seuilsPour(ipp).get(FC).max(), "gardé après un redémarrage");

        assertTrue(registre.retablirSeuil(ipp, FC));
        assertFalse(registre.retablirSeuil(ipp, FC));
        assertEquals(100, moteur.seuilsPour(ipp).get(FC).max());
        horloge.t = horloge.t.plusSeconds(60);
        mesures(s, 120, 30);
        assertEquals(1, alertesDe(s), "seuils d'origine : 120/min sonne de nouveau");
    }

    @Test
    void unReglageDangereuxEstRefuse() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        String ipp = s.patient().ipp();
        registre.admettre(s);
        double non = Double.NaN;
        for (Seuil refuse : new Seuil[]{new Seuil(FC, 50, 400, 40, 400), new Seuil(FC, 60, 60, 40, 150),
                new Seuil(FC, 50, 130, non, 160), new Seuil(FC, 50, 130, 40, non), new Seuil(FC, non, 130, 40, 160)}) {
            assertThrows(IllegalArgumentException.class, () -> registre.reglerSeuil(ipp, refuse, "medecin"), refuse.toString());
        }
        assertThrows(IllegalArgumentException.class, () -> registre.reglerSeuil("INCONNU", new Seuil(FC, 50, 130, 40, 160), "medecin"));
        assertEquals(100, moteur.seuilsPour(ipp).get(FC).max(), "rien n'a changé");
    }

    @Test
    void leReglageNeSuitPasLePatientDansUnAutreSejourMaisResteDansLeBilan() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        registre.admettre(s);
        registre.reglerSeuil(s.patient().ipp(), new Seuil(FC, 50, 130, 40, 160), "medecin");
        registre.sortir("S-1", MotifSortie.RETOUR_DOMICILE, horloge.instant().plusSeconds(60));
        assertEquals(130, registre.seuilsDe(base.sejours().parId("S-1").orElseThrow()).get(FC).max());
        registre.admettre(new Sejour("S-2", s.patient(), "USC", "101", "A", "APP-101", s.pathologie(), s.motif(), s.medecin(),
                s.modeEntree(), horloge.instant().plusSeconds(120), s.sortiePrevue(), null, null));
        assertEquals(100, moteur.seuilsPour(s.patient().ipp()).get(FC).max());
    }

    @Test
    void baseEnPanneLeReglageEstRefusePlutotQuePerdu() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        var enPanne = new com.medmon.persistance.ReglageSeuilRepository() {
            @Override public List<com.medmon.modele.ReglageSeuil> duSejour(String id) { throw new IllegalStateException("base en panne"); }
            @Override public void enregistrer(com.medmon.modele.ReglageSeuil r) { throw new IllegalStateException("base en panne"); }
            @Override public boolean retirer(String id, TypeParametre t) { throw new IllegalStateException("base en panne"); }
        };
        RegistreSejours fragile = new RegistreSejours(base.sejours(), enPanne, moteur, pipeline, attaches, null, horloge);
        assertTrue(fragile.admettre(s));
        assertThrows(IllegalStateException.class,
                () -> fragile.reglerSeuil(s.patient().ipp(), new Seuil(FC, 50, 130, 40, 160), "medecin"));
        assertEquals(100, moteur.seuilsPour(s.patient().ipp()).get(FC).max());
    }

    @Test
    void baseEnPanneLePatientEstSurveilleQuandMeme() {
        RegistreSejours fragile = new RegistreSejours(new com.medmon.persistance.SejourRepository() {
            @Override public boolean enregistrer(Sejour s) { throw new IllegalStateException("base en panne"); }
            @Override public boolean cloturer(String id, Instant q, MotifSortie m) { throw new IllegalStateException("base en panne"); }
            @Override public List<Sejour> enCours() { return List.of(); }
            @Override public java.util.Optional<Sejour> parId(String id) { return java.util.Optional.empty(); }
        }, base.reglagesSeuils(), moteur, pipeline, attaches, null, horloge);
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.FIBRILLATION_ATRIALE);
        assertTrue(fragile.admettre(s));
        assertEquals(120, moteur.seuilsPour(s.patient().ipp()).get(FC).max());
        assertTrue(fragile.sortir("S-1", MotifSortie.DECES, T0));
        assertTrue(fragile.enCours().isEmpty());
    }
}
