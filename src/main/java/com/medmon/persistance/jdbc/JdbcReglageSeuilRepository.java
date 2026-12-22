package com.medmon.persistance.jdbc;

import com.medmon.modele.ReglageSeuil;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.ReglageSeuilRepository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

/** Table {@code reglage_seuil}, en JDBC pur (PostgreSQL ou SQLite). Thread-safe. */
final class JdbcReglageSeuilRepository implements ReglageSeuilRepository {
    private final PoolConnexions pool;
    private final Dialecte dialecte;

    JdbcReglageSeuilRepository(PoolConnexions pool, Dialecte dialecte) {
        this.pool = pool;
        this.dialecte = dialecte;
    }

    @Override
    public List<ReglageSeuil> duSejour(String sejourId) {
        return pool.avecConnexion("lire les seuils réglés", c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT type, minimum, maximum, critique_min, critique_max, "
                    + "regle_par, regle_le FROM reglage_seuil WHERE sejour_id = ? ORDER BY type")) {
                ps.setString(1, sejourId);
                try (ResultSet rs = ps.executeQuery()) {
                    List<ReglageSeuil> r = new ArrayList<>();
                    while (rs.next()) {
                        Seuil s = new Seuil(TypeParametre.depuisCode(rs.getInt("type")), rs.getDouble("minimum"),
                                rs.getDouble("maximum"), critique(rs, "critique_min"), critique(rs, "critique_max"));
                        r.add(new ReglageSeuil(sejourId, s, rs.getString("regle_par"), dialecte.lireInstant(rs, "regle_le")));
                    }
                    return r;
                }
            }
        });
    }

    @Override
    public void enregistrer(ReglageSeuil r) {
        pool.avecConnexion("enregistrer un réglage de seuil", c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO reglage_seuil (sejour_id, type, minimum, maximum, "
                    + "critique_min, critique_max, regle_par, regle_le) VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
                    + "ON CONFLICT (sejour_id, type) DO UPDATE SET minimum = excluded.minimum, maximum = excluded.maximum, "
                    + "critique_min = excluded.critique_min, critique_max = excluded.critique_max, "
                    + "regle_par = excluded.regle_par, regle_le = excluded.regle_le")) {
                Seuil s = r.seuil();
                ps.setString(1, r.sejourId());
                ps.setShort(2, r.type().code());
                ps.setDouble(3, s.min());
                ps.setDouble(4, s.max());
                ecrireCritique(ps, 5, s.critiqueMin());
                ecrireCritique(ps, 6, s.critiqueMax());
                ps.setString(7, r.par());
                dialecte.ecrireInstant(ps, 8, r.le());
                return ps.executeUpdate();
            }
        });
    }

    @Override
    public boolean retirer(String sejourId, TypeParametre type) {
        return pool.avecConnexion("retirer un réglage de seuil", c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM reglage_seuil WHERE sejour_id = ? AND type = ?")) {
                ps.setString(1, sejourId);
                ps.setShort(2, type.code());
                return ps.executeUpdate() == 1;
            }
        });
    }

    /** NULL en base = pas de limite critique de ce côté (NaN dans le modèle). */
    private static double critique(ResultSet rs, String colonne) throws SQLException {
        double v = rs.getDouble(colonne);
        return rs.wasNull() ? Double.NaN : v;
    }

    private static void ecrireCritique(PreparedStatement ps, int i, double v) throws SQLException {
        if (Double.isNaN(v)) ps.setNull(i, Types.DOUBLE);
        else ps.setDouble(i, v);
    }
}
