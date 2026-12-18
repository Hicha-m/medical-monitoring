package com.medmon.persistance.postgres;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.MesureRepository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Mesures stockées dans la table {@code mesure}. Thread-safe. */
final class PostgresMesureRepository implements MesureRepository {
    private static final String INSERER = """
            INSERT INTO mesure (appareil_id, patient_id, chambre, type, valeur, horodatage)
            VALUES (?, ?, ?, ?, ?, ?)""";

    // Bornes incluses (BETWEEN) ; id départage deux mesures de même horodatage (ordre d'arrivée).
    private static final String HISTORIQUE = """
            SELECT appareil_id, patient_id, chambre, type, valeur, horodatage
            FROM mesure
            WHERE patient_id = ? AND type = ? AND horodatage BETWEEN ? AND ?
            ORDER BY horodatage, id""";

    private final PoolConnexions pool;

    PostgresMesureRepository(PoolConnexions pool) { this.pool = pool; }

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
                Horodatages.ecrire(ps, 6, m.horodatage());
                ps.executeUpdate();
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
                Horodatages.ecrire(ps, 3, depuis);
                Horodatages.ecrire(ps, 4, jusqua);
                List<Mesure> resultat = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        resultat.add(new Mesure(
                                rs.getString("appareil_id"),
                                rs.getString("patient_id"),
                                rs.getString("chambre"),
                                TypeParametre.valueOf(rs.getString("type")),
                                rs.getDouble("valeur"),
                                Horodatages.lire(rs, "horodatage")));
                    }
                }
                return resultat;
            }
        });
    }
}
