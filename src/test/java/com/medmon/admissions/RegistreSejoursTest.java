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

    /** Comme au démarrage du poste : chaque moteur a son pipeline. */
    private PipelineTraitement pipelineDe(MoteurAlertes m) {
        return new PipelineTraitement(m, base.mesures(), base.alertes(), new DiffuseurEvenements() {
            @Override public void publierMesure(Mesure mesure) { }
            @Override public void publierAlerte(Alerte a) { }
        });
    }

    @BeforeEach
    void preparer() {
        Configuration config = Configuration.charger(null);
        base = new MemoireFabrique();
        moteur = new MoteurAlertes(config.seuils(), config.reglesAlerte());
        pipeline = pipelineDe(moteur);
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

    private void tension(Sejour s, double valeur) {
        pipeline.consommer(new Mesure(s.appareilId(), s.patient().ipp(), s.chambre(), TypeParametre.PRESSION_SYSTOLIQUE,
                valeur, horloge.instant()));
    }

    /** Vu au démarrage : la première tension dépasse l'admission et est jugée avec les seuils par défaut (100–140). */
    @Test
    void uneAlerteLeveeAvantLAdmissionSeFermeAvecLesSeuilsDuPatient() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.INSUFFISANCE_RENALE);   // tension normale jusqu'à 165
        tension(s, 140.15);
        assertEquals(1, alertesDe(s), "patient inconnu : on alerte sans attendre");
        registre.admettre(s);
        assertEquals(0, alertesDe(s), "normale pour lui : fermée dès l'admission, sans attendre la tension suivante");
        assertTrue(base.alertes().actives().isEmpty());
    }

    @Test
    void uneAlerteReelleSurvitALAdmission() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.INSUFFISANCE_RENALE);
        tension(s, 195);
        registre.admettre(s);
        assertEquals(1, alertesDe(s), "195 est aussi trop haut avec ses seuils");
        Alerte a = moteur.alertesActives().get(0);
        registre.admettre(s);   // recensement : mêmes seuils
        assertEquals(List.of(a), moteur.alertesActives(), "ni fermée ni rouverte");
    }

    @Test
    void uneValeurAnormalePourCePatientSeulementAlerteDesLAdmission() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.SEPSIS);   // tension basse dès 105
        tension(s, 102);
        assertEquals(0, alertesDe(s), "normale avec les seuils par défaut");
        registre.admettre(s);
        assertEquals(1, alertesDe(s), "sans attendre la tension suivante");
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

    // ------------------------------------------------------------------ lit déjà occupé (ADR 0030)

    private List<String> idsEnCours() { return registre.enCours().stream().map(Sejour::id).toList(); }

    private List<String> idsEnAttente() { return registre.enAttenteDeLit().stream().map(Sejour::id).toList(); }

    private boolean accepte(String appareil, Sejour s, String chambre) {
        return attaches.coherente(new Mesure(appareil, s.patient().ipp(), chambre, FC, 70, T0));
    }

    private long audits(String action) { return base.traces().audit(100).stream().filter(e -> e.action().equals(action)).count(); }

    @Test
    void unDeuxiemePatientEstRefuseSurUnLitOccupe() {
        Sejour present = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        Sejour second = sejour("S-2", "101", "APP-101", Pathologie.BPCO);
        assertTrue(registre.admettre(present));
        assertFalse(registre.admettre(second));

        assertEquals(List.of("S-1"), idsEnCours(), "l'occupant n'est pas touché");
        assertTrue(base.sejours().parId("S-1").orElseThrow().enCours());
        assertTrue(base.sejours().parId("S-2").isEmpty(), "rien n'est écrit en base");
        assertEquals(List.of("S-2"), idsEnAttente());
        assertTrue(registre.jsonRefusees().contains("\"occupant\":{\"sejour\":\"S-1\""));
        assertEquals("lits", publies.getLast(), "les écrans sont prévenus");
        assertTrue(accepte("APP-101", present, "101"), "le moniteur parle toujours pour l'occupant");
        assertTrue(accepte("APP-101", second, "101"), "le patient refusé est surveillé quand même");

        registre.admettre(second);
        assertEquals(1, audits("ADMISSION_REFUSEE"), "message rejoué : noté une seule fois");
    }

    @Test
    void lAdmissionRefuseeEstAppliqueeDesQueLeLitSeLibere() {
        Sejour present = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        Sejour second = sejour("S-2", "101", "APP-101", Pathologie.FIBRILLATION_ATRIALE);
        registre.admettre(present);
        registre.admettre(second);
        registre.sortir("S-1", MotifSortie.RETOUR_DOMICILE, T0);
        assertEquals(List.of("S-2"), idsEnCours());
        assertTrue(idsEnAttente().isEmpty());
        assertEquals("[]", registre.jsonRefusees());
        assertEquals(120, moteur.seuilsPour(second.patient().ipp()).get(FC).max(), "ses propres seuils");
        assertEquals(MotifSortie.RETOUR_DOMICILE, base.sejours().parId("S-1").orElseThrow().motifSortie());
        assertFalse(accepte("APP-101", present, "101"));
    }

    @Test
    void unSoignantLibereLeLitQuandLaSortieSEstPerdue() {
        Sejour parti = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        registre.admettre(parti);
        assertThrows(IllegalArgumentException.class, () -> registre.libererLit("S-1"), "personne n'attend ce lit");
        assertThrows(IllegalArgumentException.class, () -> registre.libererLit(null));
        mesures(parti, 150, 30);
        registre.admettre(sejour("S-2", "101", "APP-101", Pathologie.BPCO));

        registre.libererLit("S-1");
        assertEquals(List.of("S-2"), idsEnCours());
        assertEquals(0, alertesDe(parti));
        assertEquals(MotifSortie.SORTIE_NON_TRANSMISE, base.sejours().parId("S-1").orElseThrow().motifSortie());
        assertThrows(IllegalArgumentException.class, () -> registre.libererLit("S-1"), "deuxième clic");
    }

    @Test
    void lePatientRefuseQuiRepartNEstPlusAttendu() {
        registre.admettre(sejour("S-1", "101", "APP-101", Pathologie.AUTRE));
        Sejour second = sejour("S-2", "101", "APP-101", Pathologie.AUTRE);
        registre.admettre(second);
        mesures(second, 150, 30);
        assertEquals(1, alertesDe(second), "surveillé malgré le refus");
        registre.sortir("S-2", MotifSortie.TRANSFERT_SERVICE, T0.plusSeconds(60));
        assertTrue(idsEnAttente().isEmpty());
        assertEquals(0, alertesDe(second));
        assertFalse(registre.signalAttendu(second.patient().ipp()));
        assertEquals(List.of("S-1"), idsEnCours());
    }

    @Test
    void leRecensementDebloqueUnLitSansRienAfficher() {
        registre.admettre(sejour("S-1", "101", "APP-101", Pathologie.AUTRE));
        publies.clear();
        registre.recevoir(new com.medmon.patients.CodecAdmission.Recensement(true, "USC"));
        registre.admettre(sejour("S-2", "101", "APP-101", Pathologie.AUTRE));
        assertFalse(publies.contains("lits"), "l'occupant peut encore se révéler parti");
        registre.recevoir(new com.medmon.patients.CodecAdmission.Recensement(false, "USC"));
        assertEquals(List.of("S-2"), idsEnCours());
        assertEquals(0, audits("ADMISSION_REFUSEE"));
    }

    @Test
    void leRecensementQuiConfirmeLesDeuxPatientsAnnonceLeConflit() {
        Sejour a = sejour("S-1", "101", "APP-101", Pathologie.AUTRE), b = sejour("S-2", "101", "APP-101", Pathologie.AUTRE);
        for (int fois = 0; fois < 2; fois++) {
            registre.recevoir(new com.medmon.patients.CodecAdmission.Recensement(true, "USC"));
            registre.admettre(a);
            registre.admettre(b);
            registre.recevoir(new com.medmon.patients.CodecAdmission.Recensement(false, "USC"));
        }
        assertEquals(List.of("S-1"), idsEnCours());
        assertEquals(List.of("S-2"), idsEnAttente());
        assertEquals("lits", publies.getLast());
        assertEquals(1, audits("ADMISSION_REFUSEE"));
    }

    @Test
    void unTransfertVersUnLitOccupeAttendEtLePatientGardeSaPlace() {
        Sejour a = sejour("S-1", "101", "APP-101", Pathologie.AUTRE), b = sejour("S-2", "102", "APP-102", Pathologie.AUTRE);
        registre.admettre(a);
        registre.admettre(b);
        assertFalse(registre.admettre(a.vers("USC", "102", "A", "APP-102")));
        assertEquals("101", registre.sejourDe(a.patient().ipp()).orElseThrow().chambre());
        assertTrue(accepte("APP-101", a, "101") && accepte("APP-102", a, "102") && accepte("APP-102", b, "102"));
        registre.sortir("S-2", MotifSortie.RETOUR_DOMICILE, T0);
        assertEquals("102", registre.sejourDe(a.patient().ipp()).orElseThrow().chambre());
        assertFalse(accepte("APP-101", a, "101"), "l'ancien moniteur ne parle plus pour lui");
    }

    @Test
    void deuxPatientsPeuventEchangerLeursLits() {
        Sejour a = sejour("S-1", "101", "APP-101", Pathologie.AUTRE), b = sejour("S-2", "102", "APP-102", Pathologie.AUTRE);
        registre.admettre(a);
        registre.admettre(b);
        registre.admettre(a.vers("USC", "102", "A", "APP-102"));
        registre.admettre(b.vers("USC", "101", "A", "APP-101"));
        assertEquals("102", registre.sejourDe(a.patient().ipp()).orElseThrow().chambre());
        assertEquals("101", registre.sejourDe(b.patient().ipp()).orElseThrow().chambre());
        assertTrue(idsEnAttente().isEmpty());
        assertTrue(accepte("APP-102", a, "102") && accepte("APP-101", b, "101"));
        assertFalse(accepte("APP-101", a, "101"));
    }

    @Test
    void leMemePatientAvecUnNouveauSejourNEstPasUnDeuxiemePatient() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        registre.admettre(s);
        assertTrue(registre.admettre(new Sejour("S-2", s.patient(), "USC", "101", "A", "APP-101", s.pathologie(), s.motif(), s.medecin(),
                s.modeEntree(), T0, s.sortiePrevue(), null, null)));
        assertEquals(List.of("S-2"), idsEnCours());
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

    private void recenser(boolean debut, String... unites) {
        for (String u : unites) registre.recevoir(new com.medmon.patients.CodecAdmission.Recensement(debut, u));
    }

    @Test
    void unTransfertEntreServicesPerduParLaLiaisonEstRetrouveParLeRecensement() {
        Sejour a = sejour("S-1", "101", "APP-101", Pathologie.SEPSIS);
        registre.admettre(a);
        recenser(true, "REA", "USC");
        registre.admettre(a.vers("REA", "113", "A", "APP-113"));
        recenser(false, "REA", "USC");
        Sejour apres = registre.sejourDe(a.patient().ipp()).orElseThrow();
        assertEquals("REA", apres.unite());
        assertEquals("113", apres.chambre());
        assertEquals(1, audits("TRANSFERT"));
    }

    @Test
    void unTransfertRefuseNeFaitPasDisparaitreLePatientAuRecensement() {
        Sejour a = sejour("S-1", "101", "APP-101", Pathologie.SEPSIS);
        Sejour b = sejour("S-2", "113", "APP-113", Pathologie.CHOC_SEPTIQUE).vers("REA", "113", "A", "APP-113");
        registre.admettre(a);
        registre.admettre(b);
        for (String[] ordre : new String[][] {{"REA", "USC"}, {"USC", "REA"}}) {
            recenser(true, ordre);
            registre.admettre(b);
            registre.admettre(a.vers("REA", "113", "A", "APP-113"));
            recenser(false, ordre);
            assertEquals(List.of("S-1", "S-2"), idsEnCours(), "il n'est plus dans la liste de l'USC, mais il y est encore");
            assertEquals(List.of("S-1"), idsEnAttente());
        }
        assertEquals("lits", publies.getLast());
        registre.sortir("S-2", MotifSortie.TRANSFERT_SERVICE, T0);
        assertEquals("REA", registre.sejourDe(a.patient().ipp()).orElseThrow().unite());
    }

    @Test
    void auRedemarrageLesSejoursEnCoursSontRecharges() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.FIBRILLATION_ATRIALE);
        registre.admettre(s);
        MoteurAlertes neuf = new MoteurAlertes(moteur.seuils(), moteur.regles());
        RegistreSejours apres = new RegistreSejours(base.sejours(), base.reglagesSeuils(), neuf, pipelineDe(neuf), attaches, base.traces(), horloge);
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
        new RegistreSejours(base.sejours(), base.reglagesSeuils(), neuf, pipelineDe(neuf), attaches, base.traces(), horloge).charger();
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
    void lesSeuilsDuServiceTouchentTousLesPatientsSaufLesPlusPrecis() {
        Sejour autre = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        Sejour fa = sejour("S-2", "102", "APP-102", Pathologie.FIBRILLATION_ATRIALE);   // FC jusqu'à 120
        Sejour regle = sejour("S-3", "103", "APP-103", Pathologie.AUTRE);
        for (Sejour s : List.of(autre, fa, regle)) registre.admettre(s);
        registre.reglerSeuil(regle.patient().ipp(), new Seuil(FC, 50, 130, 40, 160), "medecin");
        mesures(autre, 105, 1);
        pipeline.consommer(new Mesure("APP-104", "INCONNU", "104", FC, 80, horloge.instant()));
        publies.clear();

        Seuil service = new Seuil(FC, 60, 110, 40, 150);
        assertEquals(new RegistreSejours.EffetService(4, 2, 1, 1, 1, 0), registre.effetSeuilService(service));
        assertEquals(100, moteur.seuils().get(FC).max(), "l'essai n'enregistre rien");

        registre.reglerSeuilService(service, "medecin");
        assertEquals(110, moteur.seuilsPour(autre.patient().ipp()).get(FC).max());
        assertEquals(110, moteur.seuilsPour("INCONNU").get(FC).max(), "patient non identifié : seuils du service");
        assertEquals(120, moteur.seuilsPour(fa.patient().ipp()).get(FC).max(), "la maladie passe avant le service");
        assertEquals(130, moteur.seuilsPour(regle.patient().ipp()).get(FC).max(), "le réglage personnel passe avant tout");
        assertEquals(List.of("seuils"), publies, "un seul événement, quel que soit le nombre de patients");

        Sejour nouveau = sejour("S-5", "105", "APP-105", Pathologie.AUTRE);
        registre.admettre(nouveau);
        assertEquals(110, moteur.seuilsPour(nouveau.patient().ipp()).get(FC).max(), "vaut pour les admissions suivantes");
    }

    @Test
    void lesSeuilsDuServiceSurviventEtReviennentALaConfiguration() {
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        String ipp = s.patient().ipp();
        registre.admettre(s);
        var configuration = moteur.seuils();
        registre.reglerSeuilService(new Seuil(FC, 60, 110, 40, 150), "medecin");
        assertTrue(registre.jsonSeuilsService().contains("\"FREQUENCE_CARDIAQUE\":{\"par\":\"medecin\""));

        MoteurAlertes neuf = new MoteurAlertes(configuration, moteur.regles());
        RegistreSejours apres = new RegistreSejours(base.sejours(), base.reglagesSeuils(), neuf, pipelineDe(neuf), attaches, base.traces(), horloge);
        apres.charger();
        assertEquals(110, neuf.seuilsPour(ipp).get(FC).max(), "gardé après un redémarrage");
        apres.reglerSeuilService(configuration.get(FC), "medecin");
        assertEquals(100, neuf.seuilsPour(ipp).get(FC).max());
        assertTrue(base.reglagesSeuils().duSejour(com.medmon.modele.ReglageSeuil.SERVICE).isEmpty(), "valeur d'origine : plus de réglage");
    }

    @Test
    void unSeuilDeServiceDangereuxOuNonEnregistrableEstRefuse() {
        for (Seuil refuse : new Seuil[]{new Seuil(FC, 50, 400, 40, 400), new Seuil(FC, 50, 130)}) {
            assertThrows(IllegalArgumentException.class, () -> registre.reglerSeuilService(refuse, "medecin"));
            assertThrows(IllegalArgumentException.class, () -> registre.effetSeuilService(refuse));
        }
        boolean[] panne = {true};
        var capricieux = new com.medmon.persistance.ReglageSeuilRepository() {
            private void verifier() { if (panne[0]) throw new com.medmon.persistance.PersistanceException("base en panne"); }
            @Override public List<com.medmon.modele.ReglageSeuil> duSejour(String id) { verifier(); return base.reglagesSeuils().duSejour(id); }
            @Override public void enregistrer(com.medmon.modele.ReglageSeuil r) { verifier(); }
            @Override public boolean retirer(String id, TypeParametre t) { verifier(); return true; }
        };
        base.reglagesSeuils().enregistrer(new com.medmon.modele.ReglageSeuil(com.medmon.modele.ReglageSeuil.SERVICE,
                new Seuil(FC, 60, 110, 40, 150), "medecin", T0));
        RegistreSejours fragile = new RegistreSejours(base.sejours(), capricieux, moteur, pipeline, attaches, null, horloge);
        fragile.charger();
        assertThrows(com.medmon.persistance.PersistanceException.class,
                () -> fragile.reglerSeuilService(new Seuil(FC, 60, 120, 40, 150), "medecin"));
        assertEquals(100, moteur.seuils().get(FC).max(), "base en panne : la configuration reste en place");
        panne[0] = false;
        Sejour s = sejour("S-1", "101", "APP-101", Pathologie.AUTRE);
        fragile.admettre(s);
        assertEquals(110, moteur.seuilsPour(s.patient().ipp()).get(FC).max(), "relu dès que la base répond");
    }

    @Test
    void baseEnPanneLePatientEstSurveilleQuandMeme() {
        RegistreSejours fragile = new RegistreSejours(new com.medmon.persistance.SejourRepository() {
            @Override public boolean enregistrer(Sejour s) { throw new IllegalStateException("base en panne"); }
            @Override public boolean noterMouvement(Sejour s, Instant t) { throw new com.medmon.persistance.PersistanceException("panne"); }
            @Override public List<com.medmon.patients.Mouvement> mouvements(String id) { return List.of(); }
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
