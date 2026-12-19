package com.medmon.persistance.sqlite;

import com.medmon.persistance.jdbc.Dialecte;
import com.medmon.persistance.jdbc.FabriqueJdbc;
import com.medmon.persistance.jdbc.PoolConnexions;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;

/**
 * Repositories SQLite (fichier local, sans serveur), mêmes requêtes que PostgreSQL.
 * <ul>
 *   <li>Mode WAL : les lectures (historique) ne bloquent pas l'écriture.</li>
 *   <li>{@code synchronous=NORMAL} : en WAL, une coupure de courant peut perdre les dernières transactions
 *       mais ne corrompt pas la base ; c'est le réglage recommandé par SQLite pour ce mode.</li>
 *   <li>{@code busy_timeout} : SQLite n'accepte qu'un écrivain à la fois ; un autre attend au lieu d'échouer.</li>
 * </ul>
 * Instants stockés en microsecondes depuis 1970 (INTEGER), même précision que PostgreSQL.
 */
public final class SqliteFabrique extends FabriqueJdbc {

    static final Dialecte DIALECTE = new Dialecte() {
        @Override
        public String scriptSchema() { return "/sql/sqlite/schema.sql"; }

        @Override
        public String debutMinute(String colonne) { return "((" + colonne + " / 60000000) * 60000000)"; }

        @Override
        public void ecrireInstant(PreparedStatement ps, int index, Instant instant) throws SQLException {
            if (instant == null) ps.setNull(index, Types.BIGINT);
            else ps.setLong(index, Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000L),
                    instant.getNano() / 1_000));
        }

        @Override
        public Instant lireInstant(ResultSet rs, String colonne) throws SQLException {
            long micros = rs.getLong(colonne);
            if (rs.wasNull()) return null;
            return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1_000L);
        }
    };

    public SqliteFabrique(String url, int taillePool, long attenteMaxMs) {
        super(new PoolConnexions(verifierUrl(url), null, null, taillePool, attenteMaxMs,
                c -> preparer(c, url.contains("synchronous=FULL") ? "FULL" : "NORMAL")), DIALECTE);
    }

    /** {@code synchronous} vaut NORMAL, ou FULL si l'URL contient {@code synchronous=FULL} (durabilité comparable à PostgreSQL). */
    private static void preparer(java.sql.Connection c, String synchronous) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=" + synchronous);
            st.execute("PRAGMA busy_timeout=10000");
        }
    }

    private static String verifierUrl(String url) {
        if (url == null || !url.startsWith("jdbc:sqlite:")) {
            throw new IllegalArgumentException("URL SQLite attendue (jdbc:sqlite:fichier.db), reçu : " + url);
        }
        return url;
    }
}
