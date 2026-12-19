package com.medmon.persistance.jdbc;

import com.medmon.modele.AgregatMinute;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.NiveauDetail;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Mesures stockées dans les tables {@code mesure}, {@code mesure_minute} et {@code mesure_heure}, en JDBC pur,
 * quel que soit le SGBD. Format compact (ADR 0016) : type en code entier, valeur en REAL, ni chambre ni appareil
 * (ils sont dans le séjour). Thread-safe.
 */
final class JdbcMesureRepository implements MesureRepository {
    private static final String INSERER = "INSERT INTO mesure (horodatage, valeur, type, patient_id) VALUES (?, ?, ?, ?)";

    // Bornes incluses (BETWEEN).
    private static final String HISTORIQUE = """
            SELECT horodatage, valeur, type, patient_id
            FROM mesure
            WHERE patient_id = ? AND type = ? AND horodatage BETWEEN ? AND ?
            ORDER BY horodatage""";

    private static final String PURGER_AGREGATS = """
            DELETE FROM mesure_minute WHERE (patient_id, type, minute) IN
              (SELECT patient_id, type, minute FROM mesure_minute WHERE minute < ? LIMIT ?)""";
    private static final String PURGER_AGREGATS_HEURE = """
            DELETE FROM mesure_heure WHERE (patient_id, type, heure) IN
              (SELECT patient_id, type, heure FROM mesure_heure WHERE heure < ? LIMIT ?)""";
    private static final String TENDANCE = """
            SELECT patient_id, type, minute AS debut, minimum, maximum, moyenne, nombre
            FROM mesure_minute
            WHERE patient_id = ? AND type = ? AND minute BETWEEN ? AND ?
            ORDER BY minute""";
    private static final String TENDANCE_HORAIRE = """
            SELECT patient_id, type, heure AS debut, minimum, maximum, moyenne, nombre
            FROM mesure_heure
            WHERE patient_id = ? AND type = ? AND heure BETWEEN ? AND ?
            ORDER BY heure""";

    private final PoolConnexions pool;
    private final Dialecte dialecte;
    private final String agreger;
    private final String agregerHeures;
    private final String purgerMesures;

    JdbcMesureRepository(PoolConnexions pool, Dialecte dialecte) {
        this.pool = pool;
        this.dialecte = dialecte;
        String minute = dialecte.debutMinute("horodatage");
        // ON CONFLICT DO NOTHING (PostgreSQL ≥ 9.5, SQLite ≥ 3.24) : rejouer une plage déjà agrégée ne change rien.
        this.agreger = "INSERT INTO mesure_minute (patient_id, type, minute, minimum, maximum, moyenne, nombre) "
                + "SELECT patient_id, type, " + minute + ", MIN(valeur), MAX(valeur), AVG(valeur), COUNT(*) "
                + "FROM mesure WHERE horodatage >= ? AND horodatage < ? "
                + "GROUP BY patient_id, type, " + minute + " "
                + "ON CONFLICT (patient_id, type, minute) DO NOTHING";
        String heure = dialecte.debutHeure("minute");
        // Moyenne pondérée : une minute de 60 mesures compte plus qu'une minute d'une seule mesure de tension.
        this.agregerHeures = "INSERT INTO mesure_heure (patient_id, type, heure, minimum, maximum, moyenne, nombre) "
                + "SELECT patient_id, type, " + heure + ", MIN(minimum), MAX(maximum), "
                + "SUM(moyenne * nombre) / SUM(nombre), SUM(nombre) "
                + "FROM mesure_minute WHERE minute >= ? AND minute < ? "
                + "GROUP BY patient_id, type, " + heure + " "
                + "ON CONFLICT (patient_id, type, heure) DO NOTHING";
        // Purge par lots : un DELETE borné par transaction, pour ne jamais tenir longtemps de verrous ni gonfler
        // le journal de transactions pendant que les nouvelles mesures continuent d'arriver.
        String id = dialecte.identifiantLigne();
        this.purgerMesures = "DELETE FROM mesure WHERE " + id + " IN (SELECT " + id
                + " FROM mesure WHERE horodatage < ? LIMIT ?)";
    }

    private void lier(PreparedStatement ps, Mesure m) throws java.sql.SQLException {
        dialecte.ecrireInstant(ps, 1, m.horodatage());
        ps.setFloat(2, (float) m.valeur());
        ps.setShort(3, m.type().code());
        ps.setString(4, m.patientId());
    }

    @Override
    public void enregistrer(Mesure m) {
        Objects.requireNonNull(m, "mesure");
        pool.avecConnexion("enregistrer une mesure", c -> {
            try (PreparedStatement ps = c.prepareStatement(INSERER)) {
                lier(ps, m);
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
                    lier(ps, m);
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

    /** REAL garde 7 chiffres : 37.2 revient en 37.200000762939453 ; on rend la valeur envoyée (2 décimales). */
    static double arrondi(float v) {
        return Math.round(v * 100d) / 100d;
    }

    /**
     * L'appareil et la chambre ne sont plus stockés avec chaque mesure (ils sont dans le séjour) : l'historique les
     * rend vides.
     */
    @Override
    public List<Mesure> historique(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(depuis, "depuis");
        Objects.requireNonNull(jusqua, "jusqua");
        return pool.avecConnexion("lire l'historique", c -> {
            try (PreparedStatement ps = c.prepareStatement(HISTORIQUE)) {
                ps.setString(1, patientId);
                ps.setShort(2, type.code());
                dialecte.ecrireInstant(ps, 3, depuis);
                dialecte.ecrireInstant(ps, 4, jusqua);
                List<Mesure> resultat = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        resultat.add(new Mesure("", rs.getString("patient_id"), "",
                                TypeParametre.depuisCode(rs.getInt("type")), arrondi(rs.getFloat("valeur")),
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

    @Override
    public Instant dernierAgregatHeure() {
        return instantUnique("lire le dernier agrégat horaire", "SELECT MAX(heure) AS t FROM mesure_heure");
    }

    @Override
    public Instant plusAncien(NiveauDetail niveau) {
        return instantUnique("lire la plus ancienne ligne de " + niveau.table(),
                "SELECT MIN(" + niveau.colonneTemps() + ") AS t FROM " + niveau.table());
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
        return executerPlage("agréger les mesures par minute", agreger, depuis, jusqua);
    }

    @Override
    public int agregerHeures(Instant depuis, Instant jusqua) {
        return executerPlage("agréger les minutes par heure", agregerHeures, depuis, jusqua);
    }

    private int executerPlage(String quoi, String sql, Instant depuis, Instant jusqua) {
        Objects.requireNonNull(depuis, "depuis");
        Objects.requireNonNull(jusqua, "jusqua");
        if (!depuis.isBefore(jusqua)) return 0;
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                dialecte.ecrireInstant(ps, 1, depuis);
                dialecte.ecrireInstant(ps, 2, jusqua);
                return ps.executeUpdate();
            }
        });
    }

    @Override
    public int purgerMesures(Instant avant, int lotMax) {
        return purger("purger les mesures brutes", purgerMesures, avant, lotMax);
    }

    @Override
    public int purgerAgregats(Instant avant, int lotMax) {
        return purger("purger les agrégats", PURGER_AGREGATS, avant, lotMax);
    }

    @Override
    public int purgerAgregatsHeure(Instant avant, int lotMax) {
        return purger("purger les agrégats horaires", PURGER_AGREGATS_HEURE, avant, lotMax);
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
    public long lignes(NiveauDetail niveau) {
        return entierUnique("compter les lignes de " + niveau.table(), dialecte.compterLignes(niveau.table()));
    }

    @Override
    public long octetsParLigne(NiveauDetail niveau) { return dialecte.octetsParLigne(niveau); }

    @Override
    public long octetsSurDisque() {
        String sql = dialecte.tailleSurDisque();
        return sql == null ? -1 : entierUnique("mesurer la taille des tables", sql);
    }

    private long entierUnique(String quoi, String sql) {
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("n") : 0L;
            }
        });
    }

    @Override
    public List<AgregatMinute> tendance(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        return agregats("lire la tendance", TENDANCE, patientId, type, depuis, jusqua);
    }

    @Override
    public List<AgregatMinute> tendanceHoraire(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        return agregats("lire la tendance horaire", TENDANCE_HORAIRE, patientId, type, depuis, jusqua);
    }

    private List<AgregatMinute> agregats(String quoi, String sql, String patientId, TypeParametre type,
                                         Instant depuis, Instant jusqua) {
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(type, "type");
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, patientId);
                ps.setShort(2, type.code());
                dialecte.ecrireInstant(ps, 3, depuis);
                dialecte.ecrireInstant(ps, 4, jusqua);
                List<AgregatMinute> resultat = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        resultat.add(new AgregatMinute(rs.getString("patient_id"),
                                TypeParametre.depuisCode(rs.getInt("type")), dialecte.lireInstant(rs, "debut"),
                                arrondi(rs.getFloat("minimum")), arrondi(rs.getFloat("maximum")),
                                arrondi(rs.getFloat("moyenne")), rs.getInt("nombre")));
                    }
                }
                return resultat;
            }
        });
    }
}
