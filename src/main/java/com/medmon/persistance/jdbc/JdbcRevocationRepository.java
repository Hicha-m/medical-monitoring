package com.medmon.persistance.jdbc;

import com.medmon.modele.Revocation;
import com.medmon.persistance.RevocationRepository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

/** Table {@code revocation}, en JDBC pur (PostgreSQL ou SQLite). Thread-safe. */
final class JdbcRevocationRepository implements RevocationRepository {
    private final PoolConnexions pool;
    private final Dialecte dialecte;

    JdbcRevocationRepository(PoolConnexions pool, Dialecte dialecte) {
        this.pool = pool;
        this.dialecte = dialecte;
    }

    @Override
    public List<Revocation> toutes() {
        return pool.avecConnexion("lire les révocations", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT appareil_id, serie, motif, revoque_par, revoque_le FROM revocation ORDER BY revoque_le DESC");
                 ResultSet rs = ps.executeQuery()) {
                List<Revocation> r = new ArrayList<>();
                while (rs.next()) {
                    r.add(new Revocation(rs.getString("appareil_id"), rs.getString("serie"), rs.getString("motif"),
                            rs.getString("revoque_par"), dialecte.lireInstant(rs, "revoque_le")));
                }
                return r;
            }
        });
    }

    @Override
    public void ajouter(Revocation r) {
        pool.avecConnexion("enregistrer une révocation", c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO revocation (appareil_id, serie, motif, revoque_par, "
                    + "revoque_le) VALUES (?, ?, ?, ?, ?) ON CONFLICT (appareil_id, serie) DO NOTHING")) {
                ps.setString(1, r.appareilId());
                ps.setString(2, r.serie());
                ps.setString(3, r.motif());
                ps.setString(4, r.par());
                dialecte.ecrireInstant(ps, 5, r.le());
                return ps.executeUpdate();
            }
        });
    }

    @Override
    public boolean retirer(String appareilId, String serie) {
        return pool.avecConnexion("retirer une révocation", c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM revocation WHERE appareil_id = ? AND serie = ?")) {
                ps.setString(1, appareilId);
                ps.setString(2, serie);
                return ps.executeUpdate() == 1;
            }
        });
    }
}
