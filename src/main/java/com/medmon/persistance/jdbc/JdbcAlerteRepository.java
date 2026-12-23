package com.medmon.persistance.jdbc;

import com.medmon.modele.Alerte;
import com.medmon.modele.Gravite;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.PersistanceException;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Alertes stockées dans la table {@code alerte}, en JDBC pur, quel que soit le SGBD. Thread-safe. */
final class JdbcAlerteRepository implements AlerteRepository {
    private static final String INSERER = """
            INSERT INTO alerte (patient_id, chambre, type, niveau, gravite, valeur_declenchement, debut, fin)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            RETURNING id""";

    private static final String FERMER = "UPDATE alerte SET fin = ? WHERE id = ?";

    private static final String ACTIVES = """
            SELECT id, patient_id, chambre, type, niveau, gravite, valeur_declenchement, debut, fin
            FROM alerte
            WHERE fin IS NULL
            ORDER BY debut, id""";

    private static final String RECENTES = """
            SELECT id, patient_id, chambre, type, niveau, gravite, valeur_declenchement, debut, fin
            FROM alerte
            WHERE debut >= ? OR fin IS NULL
            ORDER BY debut DESC, id DESC
            LIMIT 500""";

    private final PoolConnexions pool;
    private final Dialecte dialecte;

    JdbcAlerteRepository(PoolConnexions pool, Dialecte dialecte) {
        this.pool = pool;
        this.dialecte = dialecte;
    }

    @Override
    public Alerte ouvrir(Alerte a) {
        Objects.requireNonNull(a, "alerte");
        if (a.id() != null) throw new IllegalArgumentException("alerte déjà enregistrée (id=" + a.id() + ")");
        Objects.requireNonNull(a.patientId(), "patientId");
        Objects.requireNonNull(a.chambre(), "chambre");
        Objects.requireNonNull(a.type(), "type");
        Objects.requireNonNull(a.niveau(), "niveau");
        Objects.requireNonNull(a.debut(), "debut");
        long id = pool.avecConnexion("ouvrir une alerte", c -> {
            try (PreparedStatement ps = c.prepareStatement(INSERER)) {
                ps.setString(1, a.patientId());
                ps.setString(2, a.chambre());
                ps.setString(3, a.type().name());
                ps.setString(4, a.niveau().name());
                ps.setString(5, a.gravite().name());
                ps.setDouble(6, a.valeurDeclenchement());
                dialecte.ecrireInstant(ps, 7, a.debut());
                dialecte.ecrireInstant(ps, 8, a.fin());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
        return a.avecId(id);
    }

    @Override
    public void fermer(Alerte a) {
        Objects.requireNonNull(a, "alerte");
        if (a.id() == null) throw new IllegalArgumentException("alerte sans id : elle n'a pas été ouverte");
        if (a.fin() == null) throw new IllegalArgumentException("alerte sans instant de fin (id=" + a.id() + ")");
        int lignes = pool.avecConnexion("fermer une alerte", c -> {
            try (PreparedStatement ps = c.prepareStatement(FERMER)) {
                dialecte.ecrireInstant(ps, 1, a.fin());
                ps.setLong(2, a.id());
                return ps.executeUpdate();
            }
        });
        if (lignes == 0) throw new PersistanceException("alerte inconnue : id=" + a.id());
    }

    @Override
    public List<Alerte> actives() {
        return pool.avecConnexion("lire les alertes actives", c -> {
            try (PreparedStatement ps = c.prepareStatement(ACTIVES);
                 ResultSet rs = ps.executeQuery()) {
                List<Alerte> resultat = new ArrayList<>();
                while (rs.next()) {
                    resultat.add(new Alerte(
                            rs.getLong("id"),
                            rs.getString("patient_id"),
                            rs.getString("chambre"),
                            TypeParametre.valueOf(rs.getString("type")),
                            NiveauAlerte.valueOf(rs.getString("niveau")),
                            Gravite.valueOf(rs.getString("gravite")),
                            rs.getDouble("valeur_declenchement"),
                            dialecte.lireInstant(rs, "debut"),
                            dialecte.lireInstant(rs, "fin")));
                }
                return resultat;
            }
        });
    }

    @Override
    public List<Alerte> recentes(java.time.Instant depuis) {
        Objects.requireNonNull(depuis, "depuis");
        return pool.avecConnexion("lire les alertes récentes", c -> {
            try (PreparedStatement ps = c.prepareStatement(RECENTES)) {
                dialecte.ecrireInstant(ps, 1, depuis);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Alerte> resultat = new ArrayList<>();
                    while (rs.next()) resultat.add(lire(rs));
                    return resultat;
                }
            }
        });
    }

    @Override
    public void deplacer(String patientId, String chambre) {
        pool.avecConnexion("déplacer les alertes d'un patient", c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE alerte SET chambre = ? WHERE patient_id = ? AND fin IS NULL")) {
                ps.setString(1, chambre);
                ps.setString(2, patientId);
                return ps.executeUpdate();
            }
        });
    }

    private Alerte lire(ResultSet rs) throws java.sql.SQLException {
        return new Alerte(
                rs.getLong("id"),
                rs.getString("patient_id"),
                rs.getString("chambre"),
                TypeParametre.valueOf(rs.getString("type")),
                NiveauAlerte.valueOf(rs.getString("niveau")),
                Gravite.valueOf(rs.getString("gravite")),   // sans elle, une alerte critique revenait « avertissement » à l'écran
                rs.getDouble("valeur_declenchement"),
                dialecte.lireInstant(rs, "debut"),
                dialecte.lireInstant(rs, "fin"));
    }

    @Override
    public List<Alerte> duPatient(String patientId, java.time.Instant depuis, java.time.Instant jusqua) {
        return pool.avecConnexion("lire les alertes d'un patient", c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT id, patient_id, chambre, type, niveau, gravite, valeur_declenchement, debut, fin
                    FROM alerte WHERE patient_id = ? AND debut BETWEEN ? AND ? ORDER BY debut, id""")) {
                ps.setString(1, patientId);
                dialecte.ecrireInstant(ps, 2, depuis);
                dialecte.ecrireInstant(ps, 3, jusqua);
                List<Alerte> l = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) l.add(lire(rs));
                }
                return l;
            }
        });
    }

    @Override
    public java.util.Optional<Alerte> parId(long id) {
        return pool.avecConnexion("lire une alerte", c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT id, patient_id, chambre, type, niveau, gravite, valeur_declenchement, debut, fin
                    FROM alerte WHERE id = ?""")) {
                ps.setLong(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? java.util.Optional.of(lire(rs)) : java.util.Optional.<Alerte>empty();
                }
            }
        });
    }
}
