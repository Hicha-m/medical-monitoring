package com.medmon.patients;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Patients pseudo-aléatoires : reproductibles, plausibles, et transportables par le protocole SIH. */
class GenerateurPatientsTest {
    private static final LocalDate JOUR = LocalDate.of(2027, 1, 7);

    @Test
    void memeGraineMemesPatients() {
        GenerateurPatients a = new GenerateurPatients(2027), b = new GenerateurPatients(2027);
        for (int i = 0; i < 200; i++) assertEquals(a.suivante(JOUR), b.suivante(JOUR));
        assertNotEquals(new GenerateurPatients(1).suivante(JOUR).patient(), new GenerateurPatients(2).suivante(JOUR).patient());
    }

    @Test
    void identitesCompletesEtPlausibles() {
        GenerateurPatients g = new GenerateurPatients(7);
        Set<String> nirs = new HashSet<>();
        int readmissions = 0;
        Set<String> ipps = new HashSet<>();
        for (int i = 0; i < 2000; i++) {
            GenerateurPatients.Admission ad = g.suivante(JOUR, x -> true, UniteSoins.values()[i % 2]);
            Patient p = ad.patient();
            assertFalse(p.nom().isBlank());
            assertFalse(p.prenom().isBlank());
            assertTrue(GenerateurPatients.nirValide(p.nir()), "NIR invalide : " + p.nir());
            assertTrue(p.telephone().startsWith("06 39 98") || p.telephone().startsWith("01 99 00"),
                    "numéro hors des plages réservées à la fiction : " + p.telephone());
            int age = p.age(JOUR);
            assertTrue(age >= ad.pathologie().ageMin() && age <= ad.pathologie().ageMax(),
                    ad.pathologie() + " à " + age + " ans");
            assertTrue(p.tailleCm() >= 140 && p.tailleCm() <= 210, "taille " + p.tailleCm());
            assertTrue(ad.dureeJours() > 0);
            if (!ipps.add(p.ipp())) readmissions++;
            else assertTrue(nirs.add(p.nir()), "deux patients différents avec le même NIR");
        }
        assertTrue(readmissions > 20 && readmissions < 200, "réadmissions : " + readmissions);
    }

    @Test
    void lAdmissionTientDansUneLigneDuProtocole() {
        GenerateurPatients g = new GenerateurPatients(3);
        Instant t = Instant.parse("2027-01-07T08:00:00Z");
        for (int i = 0; i < 2000; i++) {
            GenerateurPatients.Admission ad = g.suivante(JOUR, p -> true, UniteSoins.values()[i % 2]);
            Sejour s = new Sejour("S-" + i, ad.patient(), "USC", "1" + (i % 30), "A", "APP-" + i, ad.pathologie().name(),
                    ad.motif(), ad.medecin(), ad.modeEntree(), t, t.plusSeconds(86_400), null, null);
            String ligne = CodecAdmission.admission(s);
            assertTrue(ligne.length() < 1024, "ligne trop longue : " + ligne.length());
        }
    }
}
