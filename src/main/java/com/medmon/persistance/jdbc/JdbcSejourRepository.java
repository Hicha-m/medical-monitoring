package com.medmon.persistance.jdbc;

import com.medmon.patients.MotifSortie;
import com.medmon.patients.Patient;
import com.medmon.patients.Sejour;
import com.medmon.persistance.SejourRepository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Tables {@code patient} et {@code sejour}, en JDBC pur (PostgreSQL ou SQLite). Thread-safe. */
final class JdbcSejourRepository implements SejourRepository {
    private static final String COLONNES_PATIENT = "ipp, nom, prenom, sexe, date_naissance, nir, groupe_sanguin, taille_cm, "
            + "poids_kg, telephone, adresse, code_postal, ville, allergies, antecedents, traitement, medecin_traitant, "
            + "personne_prevenir, lien_prevenir, telephone_prevenir";
    // INSERT ... ON CONFLICT DO UPDATE : PostgreSQL ≥ 9.5 et SQLite ≥ 3.24, même syntaxe.
    private static final String PATIENT = "INSERT INTO patient (" + COLONNES_PATIENT + ") VALUES "
            + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (ipp) DO UPDATE SET "
            + "nom = excluded.nom, prenom = excluded.prenom, sexe = excluded.sexe, date_naissance = excluded.date_naissance, "
            + "nir = excluded.nir, groupe_sanguin = excluded.groupe_sanguin, taille_cm = excluded.taille_cm, "
            + "poids_kg = excluded.poids_kg, telephone = excluded.telephone, adresse = excluded.adresse, "
            + "code_postal = excluded.code_postal, ville = excluded.ville, allergies = excluded.allergies, "
            + "antecedents = excluded.antecedents, traitement = excluded.traitement, "
            + "medecin_traitant = excluded.medecin_traitant, personne_prevenir = excluded.personne_prevenir, "
            + "lien_prevenir = excluded.lien_prevenir, telephone_prevenir = excluded.telephone_prevenir";
    // Un séjour clos n'est pas modifié (WHERE) : 0 ligne touchée.
    private static final String SEJOUR = "INSERT INTO sejour (id, ipp, unite, chambre, lit, appareil_id, pathologie, "
            + "motif, medecin, mode_entree, admission, sortie_prevue) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT (id) DO UPDATE SET unite = excluded.unite, chambre = excluded.chambre, lit = excluded.lit, "
            + "appareil_id = excluded.appareil_id, pathologie = excluded.pathologie, motif = excluded.motif, "
            + "medecin = excluded.medecin, sortie_prevue = excluded.sortie_prevue WHERE sejour.sortie IS NULL";
    private static final String CLOTURER = "UPDATE sejour SET sortie = ?, motif_sortie = ? WHERE id = ? AND sortie IS NULL";
    private static final String LIRE = "SELECT s.id, s.unite, s.chambre, s.lit, s.appareil_id, s.pathologie, s.motif, "
            + "s.medecin, s.mode_entree, s.admission, s.sortie_prevue, s.sortie, s.motif_sortie, p.* "
            + "FROM sejour s JOIN patient p ON p.ipp = s.ipp ";

    private final PoolConnexions pool;
    private final Dialecte dialecte;

    JdbcSejourRepository(PoolConnexions pool, Dialecte dialecte) {
        this.pool = pool;
        this.dialecte = dialecte;
    }

    @Override
    public boolean enregistrer(Sejour s) {
        Objects.requireNonNull(s, "sejour");
        return pool.avecConnexion("enregistrer un séjour", c -> {
            c.setAutoCommit(false);
            try {
                ecrirePatient(c, s.patient());
                int n;
                try (PreparedStatement ps = c.prepareStatement(SEJOUR)) {
                    ps.setString(1, s.id());
                    ps.setString(2, s.patient().ipp());
                    ps.setString(3, s.unite());
                    ps.setString(4, s.chambre());
                    ps.setString(5, s.lit() == null ? "A" : s.lit());
                    ps.setString(6, s.appareilId());
                    ps.setString(7, s.pathologie());
                    ps.setString(8, s.motif() == null ? "" : s.motif());
                    ps.setString(9, s.medecin());
                    ps.setString(10, s.modeEntree());
                    dialecte.ecrireInstant(ps, 11, s.admission());
                    dialecte.ecrireInstant(ps, 12, s.sortiePrevue());
                    n = ps.executeUpdate();
                }
                c.commit();
                return n == 1;
            } catch (SQLException | RuntimeException e) {
                try { c.rollback(); } catch (SQLException ignoree) { /* connexion sans doute cassée */ }
                throw e;
            } finally {
                try { c.setAutoCommit(true); } catch (SQLException ignoree) { /* vérifiée au retour au pool */ }
            }
        });
    }

    private void ecrirePatient(Connection c, Patient p) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(PATIENT)) {
            int i = 1;
            ps.setString(i++, p.ipp());
            ps.setString(i++, p.nom());
            ps.setString(i++, p.prenom());
            ps.setString(i++, p.sexe());
            dialecte.ecrireDate(ps, i++, p.dateNaissance());
            ps.setString(i++, p.nir());
            ps.setString(i++, p.groupeSanguin());
            ps.setInt(i++, p.tailleCm());
            ps.setDouble(i++, p.poidsKg());
            ps.setString(i++, p.telephone());
            ps.setString(i++, p.adresse());
            ps.setString(i++, p.codePostal());
            ps.setString(i++, p.ville());
            ps.setString(i++, p.allergies());
            ps.setString(i++, p.antecedents());
            ps.setString(i++, p.traitement());
            ps.setString(i++, p.medecinTraitant());
            ps.setString(i++, p.personnePrevenir());
            ps.setString(i++, p.lienPrevenir());
            ps.setString(i, p.telephonePrevenir());
            ps.executeUpdate();
        }
    }

    @Override
    public boolean cloturer(String sejourId, Instant sortie, MotifSortie motif) {
        return pool.avecConnexion("clore un séjour", c -> {
            try (PreparedStatement ps = c.prepareStatement(CLOTURER)) {
                dialecte.ecrireInstant(ps, 1, sortie);
                ps.setString(2, motif.name());
                ps.setString(3, sejourId);
                return ps.executeUpdate() == 1;
            }
        });
    }

    @Override
    public List<Sejour> enCours() {
        return lire("lire les séjours en cours", LIRE + "WHERE s.sortie IS NULL ORDER BY s.chambre, s.lit", null);
    }

    @Override
    public List<Sejour> termines(int max) {
        return lire("lire les séjours terminés", LIRE + "WHERE s.sortie IS NOT NULL ORDER BY s.sortie DESC LIMIT "
                + Math.max(1, Math.min(max, 1000)), null);
    }

    @Override
    public Optional<Sejour> parId(String sejourId) {
        return lire("lire un séjour", LIRE + "WHERE s.id = ?", sejourId).stream().findFirst();
    }

    private List<Sejour> lire(String quoi, String sql, String parametre) {
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                if (parametre != null) ps.setString(1, parametre);
                List<Sejour> r = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) r.add(sejour(rs));
                }
                return r;
            }
        });
    }

    private Sejour sejour(ResultSet rs) throws SQLException {
        Patient p = new Patient(rs.getString("ipp"), rs.getString("nom"), rs.getString("prenom"), rs.getString("sexe"),
                dialecte.lireDate(rs, "date_naissance"), rs.getString("nir"), rs.getString("groupe_sanguin"),
                rs.getInt("taille_cm"), Math.round(rs.getDouble("poids_kg") * 10) / 10.0, rs.getString("telephone"),
                rs.getString("adresse"), rs.getString("code_postal"), rs.getString("ville"), rs.getString("allergies"),
                rs.getString("antecedents"), rs.getString("traitement"), rs.getString("medecin_traitant"),
                rs.getString("personne_prevenir"), rs.getString("lien_prevenir"), rs.getString("telephone_prevenir"));
        String motif = rs.getString("motif_sortie");
        return new Sejour(rs.getString("id"), p, rs.getString("unite"), rs.getString("chambre"), rs.getString("lit"),
                rs.getString("appareil_id"), rs.getString("pathologie"), rs.getString("motif"), rs.getString("medecin"),
                rs.getString("mode_entree"), dialecte.lireInstant(rs, "admission"), dialecte.lireInstant(rs, "sortie_prevue"),
                dialecte.lireInstant(rs, "sortie"), motif == null ? null : MotifSortie.valueOf(motif));
    }
}
