package com.medmon.interop;

import com.medmon.modele.Mesure;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Patient;
import com.medmon.patients.Sejour;
import com.medmon.persistance.MesureRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.medmon.modele.TypeParametre.*;
import static org.junit.jupiter.api.Assertions.*;

/** Export FHIR R4 et HL7 v2 (ADR 0024). La conformité des ressources est vérifiée à part : docs/interoperabilite.md. */
class ServiceInteropTest {
    private static final Instant T = Instant.parse("2026-12-21T10:00:00Z");
    private static final String BASE = "https://poste/fhir";
    private static final Map<TypeParametre, Seuil> SEUILS = Map.of(
            FREQUENCE_CARDIAQUE, new Seuil(FREQUENCE_CARDIAQUE, 60, 100, 40, 150),
            SATURATION_OXYGENE, new Seuil(SATURATION_OXYGENE, 88, 100, 85, Double.NaN),
            PRESSION_SYSTOLIQUE, new Seuil(PRESSION_SYSTOLIQUE, 100, 140, 91, 180));
    private final Sejour sejour = new Sejour("S1-1", new Patient("800000001", "Le|Goff", "Anne", "F",
            LocalDate.of(1950, 3, 2), "2500375000000", "A+", 165, 60, "0199000000", "1 rue X", "75001", "Paris", "", "", "",
            "", "Paul", "fils", "0199000001"), "USC", "104", "A", "APP-104", "BPCO", "Exacerbation de BPCO", "Dr Roux",
            "Urgences", T.minusSeconds(3600), null, null, null);
    private final List<Mesure> base = new ArrayList<>();
    private final ServiceInterop service = new ServiceInterop(() -> List.of(sejour),
            ipp -> Optional.of(sejour).filter(s -> s.patient().ipp().equals(ipp)), s -> SEUILS,
            new MesureRepository() {
                @Override public void enregistrer(Mesure m) { base.add(m); }
                @Override public List<Mesure> historique(String p, TypeParametre t, Instant de, Instant a) {
                    return base.stream().filter(m -> m.patientId().equals(p) && m.type() == t
                            && !m.horodatage().isBefore(de) && !m.horodatage().isAfter(a)).toList();
                }
            }, () -> List.copyOf(base), Clock.fixed(T, ZoneOffset.UTC));

    private void mesure(TypeParametre t, double v, Instant a) {
        base.add(new Mesure("APP-104", "800000001", "104", t, v, a));
    }

    private static int compter(String texte, String motif) {
        return texte.split(java.util.regex.Pattern.quote(motif), -1).length - 1;
    }

    @Test
    void patientSansDonneesAdministratives() {
        var r = service.fhir(BASE, "/Patient/800000001", Map.of());
        assertEquals(200, r.statut());
        assertTrue(r.corps().contains("\"birthDate\":\"1950-03-02\"") && r.corps().contains("\"gender\":\"female\""), r.corps());
        assertFalse(r.corps().contains("2500375000000"), "le NIR ne sort pas");
        assertFalse(r.corps().contains("0199000000"), "le téléphone ne sort pas");
        assertEquals("800000001", r.patient(), "pour le journal d'audit");
    }

    @Test
    void valeurInterpreteeAvecLesSeuilsDuPatient() {
        mesure(SATURATION_OXYGENE, 90, T);          // normale pour ce patient BPCO, basse pour un adulte sain
        mesure(FREQUENCE_CARDIAQUE, 160, T);        // critique
        String c = service.fhir(BASE, "/Observation/$lastn", Map.of("patient", "Patient/800000001")).corps();
        assertTrue(c.contains("\"code\":\"N\"") && c.contains("\"code\":\"HH\""), c);
        assertTrue(c.contains("\"low\":{\"value\":88,"), c);
        assertTrue(c.contains("2708-6") && c.contains("59408-5"), "code du profil et code de l'oxymètre");
    }

    @Test
    void tensionEnUneSeuleObservation() {
        mesure(PRESSION_SYSTOLIQUE, 120, T);
        mesure(PRESSION_DIASTOLIQUE, 70, T.plusMillis(3));
        var r = service.fhir(BASE, "/Observation/$lastn", Map.of("patient", "800000001", "code", "http://loinc.org|85354-9"));
        assertTrue(r.corps().contains("\"total\":1,"), r.corps());
        assertTrue(r.corps().contains("8480-6") && r.corps().contains("8462-4"), r.corps());
        base.removeLast();
        assertTrue(service.fhir(BASE, "/Observation/$lastn", Map.of("patient", "800000001")).corps()
                .contains("dataAbsentReason"), "diastolique manquante signalée, pas inventée");
    }

    @Test
    void rechercheBorneeParLeSejourLaPeriodeEtLeNombre() {
        mesure(FREQUENCE_CARDIAQUE, 70, sejour.admission().minusSeconds(60));   // avant l'admission
        for (int i = 0; i < 5; i++) mesure(FREQUENCE_CARDIAQUE, 70 + i, T.minusSeconds(i));
        String c = service.fhir(BASE, "/Observation", Map.of("patient", "800000001", "code", "8867-4",
                "ge", "2026-12-21T06:00:00Z", "le", "2026-12-21T11:00:00Z", "_count", "2")).corps();
        assertTrue(c.contains("\"total\":5,"), c);
        assertEquals(2, compter(c, "\"fullUrl\""));
        assertEquals(400, service.fhir(BASE, "/Observation", Map.of("patient", "800000001", "ge", "2026-01-01")).statut());
        assertEquals(400, service.fhir(BASE, "/Observation", Map.of("patient", "800000001", "ge", "hier")).statut());
        assertEquals(400, service.fhir(BASE, "/Observation", Map.of()).statut());
        assertFalse(service.fhir(BASE, "/Observation", Map.of("patient", "800000001", "code", "inconnu")).corps()
                .contains("\"entry\""), "FHIR interdit un tableau vide");
    }

    @Test
    void appareilInconnuOmisPasVide() {
        base.add(new Mesure("", "800000001", "104", FREQUENCE_CARDIAQUE, 70, T));
        assertFalse(service.fhir(BASE, "/Observation", Map.of("patient", "800000001")).corps().contains("device"));
    }

    @Test
    void erreursEnOperationOutcome() {
        var r = service.fhir(BASE, "/Patient/999", Map.of());
        assertEquals(404, r.statut());
        assertTrue(r.corps().startsWith("{\"resourceType\":\"OperationOutcome\""), r.corps());
        assertEquals(404, service.fhir(BASE, "/Medication", Map.of()).statut());
        assertEquals(200, service.fhir(BASE, "/metadata", Map.of()).statut());
    }

    @Test
    void messageOru() {
        mesure(SATURATION_OXYGENE, 84.04, T);
        mesure(FREQUENCE_CARDIAQUE, 72, T);
        var r = service.oru(Map.of("patient", "800000001"));
        String[] seg = r.corps().split("\r");
        assertEquals(6, seg.length);
        assertTrue(seg[0].startsWith("MSH|^~\\&|MEDMON|USC|SIH|") && seg[0].contains("|ORU^R01^ORU_R01|"), seg[0]);
        assertTrue(seg[1].contains("Le\\F\\Goff^Anne"), "séparateur échappé : " + seg[1]);
        assertTrue(seg[4].startsWith("OBX|1|NM|8867-4^Heart rate^LN||72|/min^^UCUM|60-100|N|||F|||"), seg[4]);
        assertTrue(seg[5].startsWith("OBX|2|NM|2708-6^") && seg[5].contains("|84|%^^UCUM|88-100|LL|"), seg[5]);
        assertEquals(404, service.oru(Map.of("patient", "x")).statut());
        assertEquals("a b\\E\\", MessageHl7.echapper("a\rb\\"), "un retour chariot ne crée pas de segment");
    }
}
