package com.medmon.persistance.postgres;

import com.medmon.persistance.jdbc.Dialecte;
import com.medmon.persistance.jdbc.FabriqueJdbc;
import com.medmon.persistance.jdbc.PoolConnexions;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * Repositories PostgreSQL (JDBC pur), sur un pool de connexions borné ({@link PoolConnexions}).
 * Une {@link java.sql.Connection} n'est jamais partagée entre deux threads ; les connexions sont
 * réutilisées et une connexion cassée est remplacée. Taille du pool : voir docs/decisions.md (D-05).
 *
 * <p>Instants : {@code timestamptz}, passés en {@link OffsetDateTime} UTC (indépendant du fuseau de la JVM
 * et de la session). PostgreSQL stocke à la microseconde.</p>
 */
public final class PostgresFabrique extends FabriqueJdbc {
    public static final int TAILLE_POOL_PAR_DEFAUT = 8;
    public static final long ATTENTE_MAX_MS = 10_000;

    static final Dialecte DIALECTE = new Dialecte() {
        @Override
        public String scriptSchema() { return "/sql/postgres/schema.sql"; }

        @Override
        public String debutMinute(String colonne) { return "date_trunc('minute', " + colonne + ")"; }

        @Override
        public void ecrireInstant(PreparedStatement ps, int index, Instant instant) throws SQLException {
            if (instant == null) ps.setNull(index, Types.TIMESTAMP_WITH_TIMEZONE);
            else ps.setObject(index, OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
        }

        @Override
        public Instant lireInstant(ResultSet rs, String colonne) throws SQLException {
            OffsetDateTime odt = rs.getObject(colonne, OffsetDateTime.class);
            return odt == null ? null : odt.toInstant();
        }
    };

    public PostgresFabrique(String url, String utilisateur, String motDePasse) {
        this(url, utilisateur, motDePasse, TAILLE_POOL_PAR_DEFAUT, ATTENTE_MAX_MS);
    }

    public PostgresFabrique(String url, String utilisateur, String motDePasse, int taillePool, long attenteMaxMs) {
        super(new PoolConnexions(verifierUrl(url), utilisateur, motDePasse, taillePool, attenteMaxMs), DIALECTE);
    }

    private static String verifierUrl(String url) {
        if (url == null || !url.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("URL PostgreSQL attendue (jdbc:postgresql:...), reçu : " + url);
        }
        return url;
    }
}
