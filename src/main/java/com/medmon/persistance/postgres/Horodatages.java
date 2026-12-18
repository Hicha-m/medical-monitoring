package com.medmon.persistance.postgres;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * Conversion {@link Instant} &lt;-&gt; timestamptz.
 * On passe par {@link OffsetDateTime} en UTC (type JDBC 4.2 pris en charge par le pilote) plutôt que
 * par java.sql.Timestamp, qui dépend du fuseau de la JVM. Le résultat est indépendant du fuseau
 * de la JVM et de celui de la session PostgreSQL.
 * PostgreSQL stocke à la microseconde : les nanosecondes au-delà sont arrondies.
 */
final class Horodatages {
    private Horodatages() {}

    static void ecrire(PreparedStatement ps, int index, Instant instant) throws SQLException {
        if (instant == null) {
            ps.setNull(index, Types.TIMESTAMP_WITH_TIMEZONE);
        } else {
            ps.setObject(index, OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
        }
    }

    static Instant lire(ResultSet rs, String colonne) throws SQLException {
        OffsetDateTime odt = rs.getObject(colonne, OffsetDateTime.class);
        return odt == null ? null : odt.toInstant();
    }
}
