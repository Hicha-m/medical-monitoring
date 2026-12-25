package com.medmon.simulateur;

import com.medmon.modele.TypeParametre;
import com.medmon.patients.CodecAdmission;
import com.medmon.patients.MotifSortie;
import com.medmon.patients.Sejour;
import com.medmon.patients.Pathologie;
import com.medmon.patients.UniteSoins;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Vie de l'unité simulée en accéléré : admissions, sorties, décès, transferts, cohérence des messages du SIH. */
class HopitalSimuleTest {
    private static final Map<TypeParametre, Duration> PERIODES = new EnumMap<>(Map.of(
            TypeParametre.FREQUENCE_CARDIAQUE, Duration.ofSeconds(1),
            TypeParametre.SATURATION_OXYGENE, Duration.ofSeconds(1),
            TypeParametre.PRESSION_SYSTOLIQUE, Duration.ofSeconds(30),
            TypeParametre.PRESSION_DIASTOLIQUE, Duration.ofSeconds(30),
            TypeParametre.FREQUENCE_RESPIRATOIRE, Duration.ofSeconds(4),
            TypeParametre.TEMPERATURE, Duration.ofSeconds(60)));

    static final class Horloge extends Clock {
        Instant t = Instant.parse("2027-01-07T08:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return t; }
    }

    private final Horloge horloge = new Horloge();
    private final List<String> sih = new ArrayList<>();
    private final List<AppareilSimule> appareils = new ArrayList<>();

    private HopitalSimule hopital(double taux, double acceleration) { return hopital(taux, acceleration, 0, 0); }

    private HopitalSimule hopital(double taux, double acceleration, double partReanimation, int litsReserves) {
        for (int i = 0; i < 20; i++) {
            var voies = new PhysiologiePatient(Pathologie.AUTRE, PERIODES, new Random(i), 0).voies();
            appareils.add(new AppareilSimule("APP-" + (101 + i), "", String.valueOf(101 + i), voies, null, "localhost", 1,
                    Duration.ofSeconds(1)));
        }
        HopitalSimule h = new HopitalSimule(new HopitalSimule.Reglages(partReanimation, litsReserves, 2027, acceleration, taux,
                Duration.ofMinutes(60), Duration.ofMinutes(180), 0, 0), appareils, PERIODES, horloge);
        h.relierSih(sih::add);
        return h;
    }

    @Test
    void auDemarrageLesLitsOccupesSontAnnoncesPuisBranches() throws Exception {
        HopitalSimule h = hopital(1, 1);
        h.remplir();
        assertEquals(20, h.litsOccupes());
        assertEquals(20, sih.size());
        for (AppareilSimule a : appareils) {
            assertFalse(a.enVeille());
            var s = h.sejourDe(a.appareilId()).orElseThrow();
            assertEquals(s.patient().ipp(), a.patientId(), "le moniteur parle pour le patient admis");
            assertTrue(s.admission().isBefore(horloge.t.plusSeconds(1)));
        }
        for (String l : sih) assertInstanceOf(CodecAdmission.Admission.class, CodecAdmission.decoder(l));
    }

    @Test
    void unMoisAccelereResteCoherent() throws Exception {
        unMoisCoherent(0);
    }

    @Test
    void unMoisAvecDeuxServicesResteCoherent() throws Exception {
        assertTrue(unMoisCoherent(0.4) > 0, "aucun transfert de l'USC vers la réanimation");
    }

    /** @return nombre de transferts vus par le SIH */
    private int unMoisCoherent(double partReanimation) throws Exception {
        HopitalSimule h = hopital(0.85, 2000, partReanimation, 1);   // 1 jour de séjour = 43 s
        h.remplir();
        // 30 jours accélérés, plus le ménage et les dégradations (temps réel) : 4 h simulées, un tour par 10 s.
        for (int i = 0; i < 4 * 360; i++) {
            horloge.t = horloge.t.plusSeconds(10);
            h.tic();
        }
        Map<String, String> litDuSejour = new HashMap<>();
        Map<String, String> occupant = new HashMap<>();   // chambre → séjour en cours
        Map<String, String> ippDuSejour = new HashMap<>();
        var presents = new java.util.HashSet<String>();
        var decedes = new java.util.HashSet<String>();
        EnumSet<MotifSortie> motifs = EnumSet.noneOf(MotifSortie.class);
        int admissions = 0, sorties = 0, transferts = 0;
        for (String l : sih) {
            switch (CodecAdmission.decoder(l)) {
                case CodecAdmission.Admission a -> {
                    String avant = litDuSejour.get(a.sejour().id());
                    if (avant != null) {   // même séjour, autre lit : transfert vers la réanimation
                        transferts++;
                        assertEquals("REA", a.sejour().unite());
                        assertEquals(a.sejour().id(), occupant.remove(avant));
                        assertNull(occupant.put(a.sejour().chambre(), a.sejour().id()), "réanimation : lit déjà occupé");
                        litDuSejour.put(a.sejour().id(), a.sejour().chambre());
                        continue;
                    }
                    admissions++;
                    assertEquals(a.sejour().unite(), a.sejour().pathologieConnue().unite().name(), "maladie d'un autre service");
                    assertNull(occupant.put(a.sejour().chambre(), a.sejour().id()), "deux patients dans le même lit");
                    String ipp = a.sejour().patient().ipp();
                    assertTrue(presents.add(ipp), "un patient dans deux lits : " + ipp);
                    assertFalse(decedes.contains(ipp), "un patient décédé réadmis : " + ipp);
                    ippDuSejour.put(a.sejour().id(), ipp);
                    litDuSejour.put(a.sejour().id(), a.sejour().chambre());
                }
                case CodecAdmission.Sortie s -> {
                    sorties++;
                    motifs.add(s.motif());
                    String ipp = ippDuSejour.get(s.sejourId());
                    presents.remove(ipp);
                    if (s.motif() == MotifSortie.DECES) decedes.add(ipp);
                    String chambre = litDuSejour.get(s.sejourId());
                    assertNotNull(chambre, "sortie d'un séjour jamais admis");
                    assertEquals(s.sejourId(), occupant.remove(chambre));
                }
                case CodecAdmission.Recensement r -> fail("pas de recensement sans reconnexion");
            }
        }
        assertTrue(sorties > 40, "sorties : " + sorties);
        assertEquals(admissions - sorties, h.litsOccupes());
        assertTrue(motifs.contains(MotifSortie.RETOUR_DOMICILE), motifs.toString());
        assertEquals(partReanimation == 0, motifs.contains(MotifSortie.TRANSFERT_REANIMATION), motifs.toString());
        assertTrue(motifs.size() >= 3, "plusieurs issues différentes : " + motifs);
        for (AppareilSimule a : appareils) {
            assertEquals(h.sejourDe(a.appareilId()).isEmpty(), a.enVeille(), "lit vide ⇔ moniteur en veille");
        }
        return transferts;
    }

    @Test
    void episodesSpontanesReglablesPourToutLeMonde() throws Exception {
        HopitalSimule h = hopital(1, 1);   // réglé à 0 au départ
        h.remplir();
        assertEquals(0, patientsEnEpisode());
        h.definirProbabiliteAnomalie(1);
        assertEquals(20, patientsEnEpisode(), "patients déjà présents");
        h.definirProbabiliteAnomalie(0);
        h.faireSortir("APP-101", MotifSortie.TRANSFERT_SSR);
        h.admettreMaintenant("APP-101");
        appareils.subList(1, 20).clear();
        assertEquals(0, patientsEnEpisode(), "un patient admis ensuite suit le réglage");
        assertThrows(IllegalArgumentException.class, () -> h.definirProbabiliteAnomalie(1.5));
        assertThrows(IllegalArgumentException.class, () -> h.definirProbabiliteAnomalie(Double.NaN));
    }

    private long patientsEnEpisode() {
        return appareils.stream().filter(a -> a.voies().stream().anyMatch(v -> {
            v.generateur().suivante();
            return v.generateur().etat() != EtatPatient.NORMAL;
        })).count();
    }

    @Test
    void sortieDemandeeParLaRegie() throws Exception {
        HopitalSimule h = hopital(1, 1);
        h.remplir();
        String id = h.sejourDe("APP-101").orElseThrow().id();
        assertTrue(h.faireSortir("APP-101", MotifSortie.TRANSFERT_SSR));
        assertFalse(h.faireSortir("APP-101", MotifSortie.TRANSFERT_SSR), "lit déjà vide");
        assertTrue(appareils.get(0).enVeille());
        assertEquals(new CodecAdmission.Sortie(id, MotifSortie.TRANSFERT_SSR, horloge.t),
                CodecAdmission.decoder(sih.get(sih.size() - 1)));

        List<String> etat = h.etatPourReconnexion();
        assertTrue(etat.contains(sih.get(sih.size() - 1)), "la sortie est renvoyée à la reconnexion");
        assertEquals(new CodecAdmission.Recensement(true, "USC"), CodecAdmission.decoder(etat.get(1)));
        assertEquals(new CodecAdmission.Recensement(false, "USC"), CodecAdmission.decoder(etat.get(etat.size() - 1)));
        assertEquals(19 + 3, etat.size());

        assertTrue(h.admettreMaintenant("APP-101"));
        assertFalse(appareils.get(0).enVeille());
    }

    @Test
    void lOrdreDesParametresNImportePas() {
        // Trouvé au lancement : la diastolique listée avant la systolique faisait planter le simulateur.
        Map<TypeParametre, Duration> desordre = new java.util.LinkedHashMap<>();
        desordre.put(TypeParametre.PRESSION_DIASTOLIQUE, Duration.ofSeconds(30));
        desordre.put(TypeParametre.FREQUENCE_CARDIAQUE, Duration.ofSeconds(1));
        desordre.put(TypeParametre.PRESSION_SYSTOLIQUE, Duration.ofSeconds(30));
        var voies = new PhysiologiePatient(Pathologie.SEPSIS, desordre, new Random(1), 0).voies();
        assertEquals(List.of(TypeParametre.PRESSION_DIASTOLIQUE, TypeParametre.FREQUENCE_CARDIAQUE,
                TypeParametre.PRESSION_SYSTOLIQUE), voies.stream().map(v -> v.generateur().type()).toList());
        for (int i = 0; i < 5; i++) for (var v : voies) assertTrue(v.generateur().suivante() > 0);
    }

    @Test
    void transfertVersUnLitVide() throws Exception {
        HopitalSimule h = hopital(1, 1);
        h.remplir();
        Sejour avant = h.sejourDe("APP-101").orElseThrow();
        assertFalse(h.transferer("APP-101", "APP-102"), "lit d'arrivée occupé");
        h.faireSortir("APP-102", MotifSortie.RETOUR_DOMICILE);

        assertTrue(h.transferer("APP-101", "APP-102"));
        Sejour apres = h.sejourDe("APP-102").orElseThrow();
        assertEquals(avant.id(), apres.id(), "même séjour");
        assertEquals("102", apres.chambre());
        assertTrue(h.sejourDe("APP-101").isEmpty());
        assertTrue(appareils.get(0).enVeille(), "l'ancien moniteur se tait");
        assertEquals(avant.patient().ipp(), appareils.get(1).patientId());
        assertEquals(new CodecAdmission.Admission(apres), CodecAdmission.decoder(sih.get(sih.size() - 1)));
    }

    /** Fait avancer l'unité jusqu'à ce qu'un patient de l'USC commence à s'aggraver, et rend son moniteur. */
    private AppareilSimule attendreUneAggravation(HopitalSimule h) {
        for (int i = 0; i < 100_000; i++) {
            for (AppareilSimule a : appareils) {
                if (!a.enVeille() && h.uniteDe(a.appareilId()).orElseThrow() == UniteSoins.USC
                        && h.issue(a.appareilId()).orElseThrow() == MotifSortie.TRANSFERT_REANIMATION
                        && a.pilote(TypeParametre.FREQUENCE_CARDIAQUE).orElseThrow().pilote()) return a;
            }
            avancer(h, Duration.ofSeconds(10));
        }
        return fail("aucune aggravation");
    }

    private void avancer(HopitalSimule h, Duration d) {
        horloge.t = horloge.t.plus(d);
        h.tic();
    }

    private long occupes(HopitalSimule h, UniteSoins u) {
        return appareils.stream().filter(a -> h.uniteDe(a.appareilId()).orElseThrow() == u && !a.enVeille()).count();
    }

    @Test
    void deuxServicesEtUnLitDeReanimationGardeLibre() throws Exception {
        HopitalSimule h = hopital(1, 1, 0.4, 1);
        h.remplir();
        assertEquals(12, occupes(h, UniteSoins.USC));
        assertEquals(7, occupes(h, UniteSoins.REA), "8 lits, dont un gardé pour un transfert");
        assertEquals(UniteSoins.USC, h.uniteDe("APP-112").orElseThrow());
        assertEquals(UniteSoins.REA, h.uniteDe("APP-113").orElseThrow());
        avancer(h, Duration.ofHours(6));
        assertEquals(7, occupes(h, UniteSoins.REA), "pas d'admission directe dans le lit gardé");

        List<String> etat = h.etatPourReconnexion();
        assertEquals(List.of(new CodecAdmission.Recensement(true, "REA"), new CodecAdmission.Recensement(true, "USC")),
                List.of(CodecAdmission.decoder(etat.get(0)), CodecAdmission.decoder(etat.get(1))));
        assertEquals(new CodecAdmission.Recensement(false, "USC"), CodecAdmission.decoder(etat.getLast()));
    }

    @Test
    void lePatientAggraveRejointLaReanimationEtSeStabilise() throws Exception {
        HopitalSimule h = hopital(1, 1, 0.4, 1);
        h.remplir();
        AppareilSimule depart = attendreUneAggravation(h);
        Sejour avant = h.sejourDe(depart.appareilId()).orElseThrow();
        var fc = depart.pilote(TypeParametre.FREQUENCE_CARDIAQUE).orElseThrow();
        assertEquals(132, fc.cible());
        sih.clear();
        avancer(h, HopitalSimule.AVANT_REANIMATION);

        Sejour apres = sih.stream().map(this::admission).filter(s -> s != null && s.id().equals(avant.id())).findFirst().orElseThrow();
        assertEquals("REA", apres.unite());
        assertEquals(avant.patient(), apres.patient());
        assertEquals(avant.admission(), apres.admission(), "même séjour, l'historique continue");
        assertTrue(apres.sortiePrevue().isAfter(horloge.t));
        assertTrue(depart.enVeille(), "l'ancien moniteur se tait");
        assertTrue(Double.isNaN(fc.cible()), "l'aggravation est finie : les constantes reviennent vers celles de sa maladie");
        assertNotEquals(MotifSortie.TRANSFERT_REANIMATION, h.issue(apres.appareilId()).orElseThrow());
        assertTrue(sih.stream().noneMatch(l -> l.startsWith("SORTIE") && l.contains(avant.id())), "aucune sortie envoyée");
    }

    private Sejour admission(String ligne) {
        try {
            return CodecAdmission.decoder(ligne) instanceof CodecAdmission.Admission a ? a.sejour() : null;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void reanimationPleineLePatientAttendPuisPrendLePremierLitPret() throws Exception {
        HopitalSimule h = hopital(1, 1, 0.4, 0);   // aucun lit gardé : la réanimation est pleine
        h.remplir();
        assertEquals(8, occupes(h, UniteSoins.REA));
        AppareilSimule depart = attendreUneAggravation(h);
        for (AppareilSimule a : appareils.subList(12, 20)) if (a.enVeille()) h.admettreMaintenant(a.appareilId());
        String id = h.sejourDe(depart.appareilId()).orElseThrow().id();
        avancer(h, HopitalSimule.AVANT_REANIMATION.plusMinutes(1));
        assertEquals(id, h.sejourDe(depart.appareilId()).orElseThrow().id(), "il attend dans son lit");
        assertFalse(depart.enVeille(), "toujours surveillé");
        assertTrue(h.transfererVers(depart.appareilId(), UniteSoins.REA).isEmpty(), "la régie ne force pas une réanimation pleine");

        avancer(h, HopitalSimule.ATTENTE_REANIMATION);
        assertTrue(h.sejourDe(depart.appareilId()).isEmpty());
        assertTrue(sih.stream().anyMatch(l -> l.startsWith("SORTIE") && l.contains(id) && l.contains("TRANSFERT_REANIMATION")),
                "sans lit, il part vers une réanimation extérieure");
    }

    @Test
    void laRegieChoisitLeServicePasLeLit() throws Exception {
        HopitalSimule h = hopital(1, 1, 0.4, 1);
        h.remplir();
        Sejour avant = h.sejourDe("APP-101").orElseThrow();
        Sejour apres = h.transfererVers("APP-101", UniteSoins.REA).orElseThrow();
        assertEquals(avant.id(), apres.id());
        assertEquals("REA", apres.unite());
        assertTrue(h.transfererVers("APP-102", UniteSoins.REA).isEmpty(), "plus de lit libre");
        assertEquals("USC", h.transfererVers(apres.appareilId(), UniteSoins.USC).orElseThrow().unite());
        assertTrue(h.transfererVers("APP-999", UniteSoins.USC).isEmpty());
    }
}
