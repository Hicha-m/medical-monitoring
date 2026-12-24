package com.medmon.persistance.jdbc;

import com.medmon.patients.MotifSortie;
import com.medmon.patients.Mouvement;
import com.medmon.patients.Patient;
import com.medmon.patients.Sejour;
import com.medmon.persistance.PersistanceException;
import com.medmon.persistance.SejourRepository;
import com.medmon.securite.ChiffreurDonnees;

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
            + "personne_prevenir, lien_prevenir, telephone_prevenir, naissance";
    // INSERT ... ON CONFLICT DO UPDATE : PostgreSQL ≥ 9.5 et SQLite ≥ 3.24, même syntaxe.
    private static final String PATIENT = "INSERT INTO patient (" + COLONNES_PATIENT + ") VALUES "
            + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (ipp) DO UPDATE SET "
            + "nom = excluded.nom, prenom = excluded.prenom, sexe = excluded.sexe, date_naissance = excluded.date_naissance, "
            + "nir = excluded.nir, groupe_sanguin = excluded.groupe_sanguin, taille_cm = excluded.taille_cm, "
            + "poids_kg = excluded.poids_kg, telephone = excluded.telephone, adresse = excluded.adresse, "
            + "code_postal = excluded.code_postal, ville = excluded.ville, allergies = excluded.allergies, "
            + "antecedents = excluded.antecedents, traitement = excluded.traitement, "
            + "medecin_traitant = excluded.medecin_traitant, personne_prevenir = excluded.personne_prevenir, "
            + "lien_prevenir = excluded.lien_prevenir, telephone_prevenir = excluded.telephone_prevenir, "
            + "naissance = excluded.naissance";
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
    /** Chiffrement des identités (ADR 0021) ; null : en clair (bancs, tests du contrat). */
    private volatile ChiffreurDonnees chiffreur;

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
            ChiffreurDonnees ch = chiffreur;
            int i = 1;
            ps.setString(i++, p.ipp());
            ps.setString(i++, proteger(ch, p, "nom", p.nom()));
            ps.setString(i++, proteger(ch, p, "prenom", p.prenom()));
            ps.setString(i++, p.sexe());
            // Avec le chiffrement, la colonne en clair ne garde que l'année ; la date complète est dans « naissance ».
            dialecte.ecrireDate(ps, i++, ch == null ? p.dateNaissance() : p.dateNaissance().withDayOfYear(1));
            ps.setString(i++, proteger(ch, p, "nir", p.nir()));
            ps.setString(i++, p.groupeSanguin());
            ps.setInt(i++, p.tailleCm());
            ps.setDouble(i++, p.poidsKg());
            ps.setString(i++, proteger(ch, p, "telephone", p.telephone()));
            ps.setString(i++, proteger(ch, p, "adresse", p.adresse()));
            ps.setString(i++, proteger(ch, p, "code_postal", p.codePostal()));
            ps.setString(i++, proteger(ch, p, "ville", p.ville()));
            ps.setString(i++, proteger(ch, p, "allergies", p.allergies()));
            ps.setString(i++, proteger(ch, p, "antecedents", p.antecedents()));
            ps.setString(i++, proteger(ch, p, "traitement", p.traitement()));
            ps.setString(i++, proteger(ch, p, "medecin_traitant", p.medecinTraitant()));
            ps.setString(i++, proteger(ch, p, "personne_prevenir", p.personnePrevenir()));
            ps.setString(i++, p.lienPrevenir());
            ps.setString(i++, proteger(ch, p, "telephone_prevenir", p.telephonePrevenir()));
            ps.setString(i, ch == null ? null : proteger(ch, p, "naissance", p.dateNaissance().toString()));
            ps.executeUpdate();
        }
    }

    private static String contexte(String ipp, String colonne) { return "patient|" + ipp + "|" + colonne; }

    private static String proteger(ChiffreurDonnees ch, Patient p, String colonne, String valeur) {
        return ch == null ? valeur : ch.chiffrer(valeur, contexte(p.ipp(), colonne));
    }

    private String lireProtege(ResultSet rs, String colonne) throws SQLException {
        String v = rs.getString(colonne);
        if (!ChiffreurDonnees.estChiffre(v)) return v;
        ChiffreurDonnees ch = chiffreur;
        if (ch == null) throw new PersistanceException("identités chiffrées en base mais chiffrement désactivé (db.chiffrement)");
        return ch.dechiffrer(v, contexte(rs.getString("ipp"), colonne));
    }

    void utiliserChiffrement(ChiffreurDonnees ch) { this.chiffreur = ch; }

    /**
     * À l'ouverture de la base : vérifie que la clé est la bonne (sinon refus de démarrer, plutôt que de mélanger deux
     * clés dans la même table), puis chiffre les patients enregistrés en clair avant l'ADR 0021.
     *
     * @return nombre de patients chiffrés
     */
    int preparerChiffrement() {
        if (chiffreur == null) return 0;   // une identité chiffrée sera refusée à la lecture (lireProtege)
        List<Patient> enClair = pool.avecConnexion("vérifier la clé de chiffrement", c -> {
            List<Patient> r = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM patient WHERE nom LIKE 'c1:%' LIMIT 1");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) patient(rs);
            } catch (ChiffreurDonnees.DechiffrementImpossibleException e) {
                throw new PersistanceException("la clé de chiffrement n'est pas celle de cette base : remettre le bon fichier "
                        + "(db.chiffrement.fichierCle), par exemple depuis une sauvegarde. Sur un poste de développement, on peut "
                        + "aussi repartir de zéro : TRUNCATE patient, sejour", e);
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM patient WHERE nom NOT LIKE 'c1:%'");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) r.add(patient(rs));
            }
            return r;
        });
        if (enClair.isEmpty()) return 0;
        pool.avecConnexion("chiffrer les identités existantes", c -> {
            c.setAutoCommit(false);
            try {
                for (Patient p : enClair) ecrirePatient(c, p);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
            // Les anciennes versions des lignes, en clair, restent dans le fichier de la table jusqu'à sa réécriture.
            String reecrire = dialecte.reecrireTable("patient");
            if (reecrire != null) {
                try (java.sql.Statement st = c.createStatement()) { st.execute(reecrire); }
            }
            return null;
        });
        return enClair.size();
    }

    @Override
    public boolean noterMouvement(Sejour s, Instant quand) {
        return pool.avecConnexion("noter un mouvement", c -> {
            List<Mouvement> connus = mouvements(c, s.id());
            Mouvement m = Mouvement.de(s, connus.isEmpty() ? s.admission() : quand);
            if (!connus.isEmpty() && connus.getLast().memePlace(m)) return false;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO mouvement (sejour_id, debut, unite, chambre, lit, "
                    + "appareil_id) VALUES (?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, m.sejourId());
                dialecte.ecrireInstant(ps, 2, m.debut());
                ps.setString(3, m.unite());
                ps.setString(4, m.chambre());
                ps.setString(5, m.lit());
                ps.setString(6, m.appareilId());
                return ps.executeUpdate() == 1;
            }
        });
    }

    @Override
    public List<Mouvement> mouvements(String sejourId) {
        return pool.avecConnexion("lire les mouvements d'un séjour", c -> mouvements(c, sejourId));
    }

    private List<Mouvement> mouvements(Connection c, String sejourId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT debut, unite, chambre, lit, appareil_id FROM mouvement "
                + "WHERE sejour_id = ? ORDER BY numero")) {
            ps.setString(1, sejourId);
            List<Mouvement> r = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    r.add(new Mouvement(sejourId, dialecte.lireInstant(rs, "debut"), rs.getString("unite"),
                            rs.getString("chambre"), rs.getString("lit"), rs.getString("appareil_id")));
                }
            }
            return r;
        }
    }

    @Override
    public List<Mouvement> dernieresPlacesDesAppareils() {
        return pool.avecConnexion("lire la dernière place des appareils", c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT sejour_id, debut, unite, chambre, lit, appareil_id FROM mouvement "
                    + "WHERE numero IN (SELECT MAX(numero) FROM mouvement WHERE appareil_id IS NOT NULL GROUP BY appareil_id)");
                 ResultSet rs = ps.executeQuery()) {
                List<Mouvement> r = new ArrayList<>();
                while (rs.next()) {
                    r.add(new Mouvement(rs.getString("sejour_id"), dialecte.lireInstant(rs, "debut"), rs.getString("unite"),
                            rs.getString("chambre"), rs.getString("lit"), rs.getString("appareil_id")));
                }
                return r;
            }
        });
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

    private Patient patient(ResultSet rs) throws SQLException {
        String naissance = lireProtege(rs, "naissance");
        return new Patient(rs.getString("ipp"), lireProtege(rs, "nom"), lireProtege(rs, "prenom"), rs.getString("sexe"),
                naissance != null ? java.time.LocalDate.parse(naissance) : dialecte.lireDate(rs, "date_naissance"),
                lireProtege(rs, "nir"), rs.getString("groupe_sanguin"),
                rs.getInt("taille_cm"), Math.round(rs.getDouble("poids_kg") * 10) / 10.0, lireProtege(rs, "telephone"),
                lireProtege(rs, "adresse"), lireProtege(rs, "code_postal"), lireProtege(rs, "ville"),
                lireProtege(rs, "allergies"), lireProtege(rs, "antecedents"), lireProtege(rs, "traitement"),
                lireProtege(rs, "medecin_traitant"), lireProtege(rs, "personne_prevenir"), rs.getString("lien_prevenir"),
                lireProtege(rs, "telephone_prevenir"));
    }

    private Sejour sejour(ResultSet rs) throws SQLException {
        Patient p = patient(rs);
        String motif = rs.getString("motif_sortie");
        return new Sejour(rs.getString("id"), p, rs.getString("unite"), rs.getString("chambre"), rs.getString("lit"),
                rs.getString("appareil_id"), rs.getString("pathologie"), rs.getString("motif"), rs.getString("medecin"),
                rs.getString("mode_entree"), dialecte.lireInstant(rs, "admission"), dialecte.lireInstant(rs, "sortie_prevue"),
                dialecte.lireInstant(rs, "sortie"), motif == null ? null : MotifSortie.valueOf(motif));
    }
}
