package com.medmon.persistance.jdbc;

import com.medmon.modele.Acquittement;
import com.medmon.modele.EntreeAudit;
import com.medmon.persistance.TraceRepository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Acquittements (colonnes de la table {@code alerte}) et journal d'audit (table {@code journal_audit}). */
final class JdbcTraceRepository implements TraceRepository {
    // Le premier acquittement fait foi : on n'écrase jamais celui d'un collègue.
    private static final String ACQUITTER = """
            UPDATE alerte SET acquittee_par = ?, acquittee_a = ?
            WHERE id = ? AND fin IS NULL AND acquittee_par IS NULL""";
    private static final String ACQUITTEMENTS = """
            SELECT id, acquittee_par, acquittee_a FROM alerte
            WHERE fin IS NULL AND acquittee_par IS NOT NULL""";
    private static final String NOTER = """
            INSERT INTO journal_audit (horodatage, utilisateur, action, detail, adresse) VALUES (?, ?, ?, ?, ?)""";
    private static final String AUDIT = """
            SELECT horodatage, utilisateur, action, detail, adresse FROM journal_audit
            ORDER BY id DESC LIMIT ?""";

    private final PoolConnexions pool;
    private final Dialecte dialecte;

    JdbcTraceRepository(PoolConnexions pool, Dialecte dialecte) {
        this.pool = pool;
        this.dialecte = dialecte;
    }

    @Override
    public boolean acquitter(long alerteId, String par, Instant a) {
        return pool.avecConnexion("acquitter une alerte", c -> {
            try (PreparedStatement ps = c.prepareStatement(ACQUITTER)) {
                ps.setString(1, par);
                dialecte.ecrireInstant(ps, 2, a);
                ps.setLong(3, alerteId);
                return ps.executeUpdate() == 1;
            }
        });
    }

    @Override
    public Map<Long, Acquittement> acquittementsActifs() {
        return pool.avecConnexion("lire les acquittements", c -> {
            try (PreparedStatement ps = c.prepareStatement(ACQUITTEMENTS); ResultSet rs = ps.executeQuery()) {
                Map<Long, Acquittement> r = new HashMap<>();
                while (rs.next()) {
                    long id = rs.getLong("id");
                    r.put(id, new Acquittement(id, rs.getString("acquittee_par"), dialecte.lireInstant(rs, "acquittee_a")));
                }
                return r;
            }
        });
    }

    @Override
    public void noter(EntreeAudit e) {
        pool.avecConnexion("écrire le journal d'audit", c -> {
            try (PreparedStatement ps = c.prepareStatement(NOTER)) {
                dialecte.ecrireInstant(ps, 1, e.horodatage());
                ps.setString(2, e.utilisateur());
                ps.setString(3, e.action());
                ps.setString(4, e.detail());
                ps.setString(5, e.adresse());
                return ps.executeUpdate();
            }
        });
    }

    @Override
    public List<EntreeAudit> audit(int max) {
        return pool.avecConnexion("lire le journal d'audit", c -> {
            try (PreparedStatement ps = c.prepareStatement(AUDIT)) {
                ps.setInt(1, max);
                try (ResultSet rs = ps.executeQuery()) {
                    List<EntreeAudit> r = new ArrayList<>();
                    while (rs.next()) {
                        r.add(new EntreeAudit(dialecte.lireInstant(rs, "horodatage"), rs.getString("utilisateur"),
                                rs.getString("action"), rs.getString("detail"), rs.getString("adresse")));
                    }
                    return r;
                }
            }
        });
    }
}
