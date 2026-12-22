package com.medmon.persistance;

import com.medmon.modele.ReglageSeuil;
import com.medmon.modele.Revocation;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.GenerateurPatients;
import com.medmon.patients.Pathologie;
import com.medmon.patients.Patient;
import com.medmon.patients.Sejour;
import com.medmon.persistance.jdbc.FabriqueJdbc;
import com.medmon.securite.ChiffreurDonnees;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** Chiffrement des identités (ADR 0021) révocations (ADR 0020) et seuils réglés (ADR 0025), vérifiés à l'identique sur SQLite et PostgreSQL. */
public final class ContratChiffrement {
    private ContratChiffrement() {}

    public interface Connexion { Connection ouvrir() throws Exception; }

    public static void verifier(Supplier<FabriqueJdbc> base, Connexion directe) throws Exception {
        byte[] cle = new byte[32];
        cle[0] = 7;
        vider(directe);
        try {
            Patient p = new GenerateurPatients(11).suivante(LocalDate.of(2027, 1, 7)).patient();
            Sejour s = new Sejour("S-CHIFFRE", p, "USC", "104", "A", "APP-104", Pathologie.BPCO.name(), "test", null, null,
                    Instant.parse("2027-01-07T08:00:00Z"), null, null, null);

            // 1) Base d'avant le chiffrement : identité en clair.
            try (FabriqueJdbc f = base.get()) {
                f.initialiserSchema();
                f.sejours().enregistrer(s);
            }
            assertTrue(contenu(directe).contains(p.nom()), "le test doit partir d'une identité en clair");

            // 2) Premier démarrage avec une clé : tout est chiffré, et la lecture rend exactement le même patient.
            try (FabriqueJdbc f = base.get()) {
                f.utiliserChiffrement(new ChiffreurDonnees(cle));
                f.initialiserSchema();
                assertEquals(p, f.sejours().parId("S-CHIFFRE").orElseThrow().patient());
                ContratSejours.verifier(f.sejours());
                assertTrue(f.joignable());
            }
            String brut = contenu(directe);
            for (String secret : new String[]{p.nom(), p.prenom(), p.nir(), p.telephone(), p.adresse(), p.ville(),
                    p.dateNaissance().toString(), p.personnePrevenir(), p.antecedents()}) {
                if (secret != null && secret.length() > 3) assertFalse(brut.contains(secret), "en clair dans la base : " + secret);
            }

            // 3) Mauvaise clé, ou chiffrement retiré : refus de démarrer au lieu de mélanger les clés.
            try (FabriqueJdbc f = base.get()) {
                f.utiliserChiffrement(new ChiffreurDonnees(new byte[32]));
                assertTrue(assertThrows(PersistanceException.class, f::initialiserSchema).getMessage().contains("clé de chiffrement"));
            }
            try (FabriqueJdbc f = base.get()) {
                f.initialiserSchema();
                assertThrows(PersistanceException.class, () -> f.sejours().parId("S-CHIFFRE"));
            }

            // 4) Révocations.
            try (FabriqueJdbc f = base.get()) {
                RevocationRepository depot = f.revocations();
                Revocation r = new Revocation("APP-104", "1f", "volé", "admin", Instant.parse("2027-01-07T08:00:00Z"));
                depot.ajouter(r);
                depot.ajouter(new Revocation("APP-104", "1f", "doublon", "autre", Instant.parse("2027-01-08T08:00:00Z")));
                assertEquals(java.util.List.of(r), depot.toutes(), "la première fait foi");
                assertTrue(depot.retirer("APP-104", "1f"));
                assertFalse(depot.retirer("APP-104", "1f"));
            }

            // 5) Seuils réglés à la main (ADR 0025), avec ou sans limite critique.
            try (FabriqueJdbc f = base.get()) {
                ReglageSeuilRepository depot = f.reglagesSeuils();
                Instant le = Instant.parse("2027-01-07T08:00:00Z");
                ReglageSeuil fc = new ReglageSeuil("S-CHIFFRE", new Seuil(TypeParametre.FREQUENCE_CARDIAQUE, 50, 110, 40, 150), "medecin", le);
                ReglageSeuil t = new ReglageSeuil("S-CHIFFRE", new Seuil(TypeParametre.TEMPERATURE, 36, 38.8), "medecin", le);
                depot.enregistrer(new ReglageSeuil("S-CHIFFRE", new Seuil(TypeParametre.FREQUENCE_CARDIAQUE, 55, 105, 45, 145), "autre", le));
                depot.enregistrer(fc);
                depot.enregistrer(t);
                assertEquals(java.util.List.of(fc, t), depot.duSejour("S-CHIFFRE"), "le dernier réglage remplace le précédent");
                assertEquals(java.util.List.of(), depot.duSejour("AUTRE"));
                assertTrue(depot.retirer("S-CHIFFRE", TypeParametre.TEMPERATURE));
                assertFalse(depot.retirer("S-CHIFFRE", TypeParametre.TEMPERATURE));
            }
        } finally {
            vider(directe);
        }
    }

    /** Tout le contenu de la table patient, tel qu'un voleur de la base le lirait. */
    private static String contenu(Connexion directe) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Connection c = directe.ouvrir(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM patient")) {
            while (rs.next()) for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) sb.append(rs.getString(i)).append('\n');
        }
        return sb.toString();
    }

    private static void vider(Connexion directe) throws Exception {
        try (Connection c = directe.ouvrir(); Statement st = c.createStatement()) {
            for (String t : new String[]{"sejour", "patient", "revocation", "reglage_seuil"}) {
                try {
                    st.execute("DELETE FROM " + t);
                } catch (java.sql.SQLException e) {
                    // première fois : la table n'existe pas encore
                }
            }
        }
    }
}
