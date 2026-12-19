package com.medmon.persistance.jdbc;

import com.medmon.modele.AgregatMinute;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.MesureRepository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Mesures stockées dans la table {@code mesure}, en JDBC pur, quel que soit le SGBD. Thread-safe. */
final class JdbcMesureRepository implements MesureRepository {
    private static final String INSERER = """
            INSERT INTO mesure (appareil_id, patient_id, chambre, type, valeur, horodatage)
            VALUES (?, ?, ?, ?, ?, ?)""";

    // Bornes incluses (BETWEEN) ; id départage deux mesures de même horodatage (ordre d'arrivée).
    private static final String HISTORIQUE = """
            SELECT appareil_id, patient_id, chambre, type, valeur, horodatage
            FROM mesure
            WHERE patient_id = ? AND type = ? AND horodatage BETWEEN ? AND ?
            ORDER BY horodatage, id""";

    // Purge par lots : un DELETE borné par transaction, pour ne jamais tenir longtemps de verrous ni gonfler
    // le journal de transactions pendant que les nouvelles mesures continuent d'arriver.
    private static final String PURGER_MESURES = """
            DELETE FROM mesure WHERE id IN (SELECT id FROM mesure WHERE horodatage < ? LIMIT ?)""";
    private static final String PURGER_AGREGATS = """
            DELETE FROM mesure_minute WHERE (patient_id, type, minute) IN
              (SELECT patient_id, type, minute FROM mesure_minute WHERE minute < ? LIMIT ?)""";
    private static final String TENDANCE = """
            SELECT patient_id, chambre, type, minute, minimum, maximum, moyenne, nombre
            FROM mesure_minute
            WHERE patient_id = ? AND type = ? AND minute BETWEEN ? AND ?
            ORDER BY minute""";

    private final PoolConnexions pool;
    private final Dialecte dialecte;
    private final String agreger;

    JdbcMesureRepository(PoolConnexions pool, Dialecte dialecte) {
        this.pool = pool;
        this.dialecte = dialecte;
        String minute = dialecte.debutMinute("horodatage");
        // ON CONFLICT DO NOTHING (PostgreSQL ≥ 9.5, SQLite ≥ 3.24) : rejouer une plage déjà agrégée ne change rien.
        this.agreger = "INSERT INTO mesure_minute (patient_id, type, minute, chambre, minimum, maximum, moyenne, nombre) "
                + "SELECT patient_id, type, " + minute + ", MAX(chambre), MIN(valeur), MAX(valeur), AVG(valeur), COUNT(*) "
                + "FROM mesure WHERE horodatage >= ? AND horodatage < ? "
                + "GROUP BY patient_id, type, " + minute + " "
                + "ON CONFLICT (patient_id, type, minute) DO NOTHING";
    }

    @Override
    public void enregistrer(Mesure m) {
        Objects.requireNonNull(m, "mesure");
        pool.avecConnexion("enregistrer une mesure", c -> {
            try (PreparedStatement ps = c.prepareStatement(INSERER)) {
                ps.setString(1, m.appareilId());
                ps.setString(2, m.patientId());
                ps.setString(3, m.chambre());
                ps.setString(4, m.type().name());
                ps.setDouble(5, m.valeur());
                dialecte.ecrireInstant(ps, 6, m.horodatage());
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * Un seul aller-retour pour tout le lot (batch JDBC), dans une transaction : tout ou rien.
     * Avec {@code reWriteBatchedInserts=true} dans l'URL, le pilote réécrit le lot en
     * INSERT multi-lignes (voir docs/decisions.md, D-06).
     */
    @Override
    public void enregistrerLot(List<Mesure> lot) {
        Objects.requireNonNull(lot, "lot");
        if (lot.isEmpty()) return;
        pool.avecConnexion("enregistrer un lot de " + lot.size() + " mesures", c -> {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(INSERER)) {
                for (Mesure m : lot) {
                    ps.setString(1, m.appareilId());
                    ps.setString(2, m.patientId());
                    ps.setString(3, m.chambre());
                    ps.setString(4, m.type().name());
                    ps.setDouble(5, m.valeur());
                    dialecte.ecrireInstant(ps, 6, m.horodatage());
                    ps.addBatch();
                }
                ps.executeBatch();
                c.commit();
            } catch (java.sql.SQLException | RuntimeException e) {
                try { c.rollback(); } catch (java.sql.SQLException ignoree) { /* connexion sans doute cassée */ }
                throw e;
            } finally {
                try { c.setAutoCommit(true); } catch (java.sql.SQLException ignoree) { /* vérifiée au retour au pool */ }
            }
            return null;
        });
    }

    @Override
    public List<Mesure> historique(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(depuis, "depuis");
        Objects.requireNonNull(jusqua, "jusqua");
        return pool.avecConnexion("lire l'historique", c -> {
            try (PreparedStatement ps = c.prepareStatement(HISTORIQUE)) {
                ps.setString(1, patientId);
                ps.setString(2, type.name());
                dialecte.ecrireInstant(ps, 3, depuis);
                dialecte.ecrireInstant(ps, 4, jusqua);
                List<Mesure> resultat = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        resultat.add(new Mesure(
                                rs.getString("appareil_id"),
                                rs.getString("patient_id"),
                                rs.getString("chambre"),
                                TypeParametre.valueOf(rs.getString("type")),
                                rs.getDouble("valeur"),
                                dialecte.lireInstant(rs, "horodatage")));
                    }
                }
                return resultat;
            }
        });
    }

    @Override
    public Instant premiereMesure() {
        return instantUnique("lire la première mesure", "SELECT MIN(horodatage) AS t FROM mesure");
    }

    @Override
    public Instant dernierAgregat() {
        return instantUnique("lire le dernier agrégat", "SELECT MAX(minute) AS t FROM mesure_minute");
    }

    private Instant instantUnique(String quoi, String sql) {
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                return rs.next() ? dialecte.lireInstant(rs, "t") : null;
            }
        });
    }

    @Override
    public int agreger(Instant depuis, Instant jusqua) {
        Objects.requireNonNull(depuis, "depuis");
        Objects.requireNonNull(jusqua, "jusqua");
        if (!depuis.isBefore(jusqua)) return 0;
        return pool.avecConnexion("agréger les mesures par minute", c -> {
            try (PreparedStatement ps = c.prepareStatement(agreger)) {
                dialecte.ecrireInstant(ps, 1, depuis);
                dialecte.ecrireInstant(ps, 2, jusqua);
                return ps.executeUpdate();
            }
        });
    }

    @Override
    public int purgerMesures(Instant avant, int lotMax) {
        return purger("purger les mesures brutes", PURGER_MESURES, avant, lotMax);
    }

    @Override
    public int purgerAgregats(Instant avant, int lotMax) {
        return purger("purger les agrégats", PURGER_AGREGATS, avant, lotMax);
    }

    private int purger(String quoi, String sql, Instant avant, int lotMax) {
        Objects.requireNonNull(avant, "avant");
        if (lotMax < 1) throw new IllegalArgumentException("lotMax doit être ≥ 1");
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                dialecte.ecrireInstant(ps, 1, avant);
                ps.setInt(2, lotMax);
                return ps.executeUpdate();
            }
        });
    }

    @Override
    public List<AgregatMinute> tendance(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(type, "type");
        return pool.avecConnexion("lire la tendance", c -> {
            try (PreparedStatement ps = c.prepareStatement(TENDANCE)) {
                ps.setString(1, patientId);
                ps.setString(2, type.name());
                dialecte.ecrireInstant(ps, 3, depuis);
                dialecte.ecrireInstant(ps, 4, jusqua);
                List<AgregatMinute> resultat = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        resultat.add(new AgregatMinute(rs.getString("patient_id"), rs.getString("chambre"),
                                TypeParametre.valueOf(rs.getString("type")), dialecte.lireInstant(rs, "minute"),
                                rs.getDouble("minimum"), rs.getDouble("maximum"), rs.getDouble("moyenne"),
                                rs.getInt("nombre")));
                    }
                }
                return resultat;
            }
        });
    }
}
