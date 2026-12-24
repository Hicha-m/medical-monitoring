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
    /** Octets par ligne, table et index compris, mesurés par scripts/banc-stockage.sql (D-23). */
    /** Octets par ligne, index compris. BRUTES = un bloc d'une minute (ADR 0018, mélange réel des 6 paramètres : 151 o pour 23 mesures en moyenne). */
    static final long OCTETS_BRUTE = 151, OCTETS_MINUTE = 122, OCTETS_HEURE = 111;

    static final Dialecte DIALECTE = new Dialecte() {
        @Override
        public String dossierMigrations() { return "/sql/postgres/migrations/"; }

        /** Verrou consultatif, relâché par PostgreSQL à la fin de la transaction, même si le programme meurt. */
        @Override
        public void commencerMigration(java.sql.Connection c) throws SQLException {
            c.setAutoCommit(false);
            try (java.sql.Statement st = c.createStatement()) {
                st.execute("SELECT pg_advisory_xact_lock(hashtext('medmon.migrations'))");
            }
        }

        @Override
        public String typeInstant() { return "TIMESTAMPTZ"; }

        @Override
        public String debutMinute(String colonne) { return "date_trunc('minute', " + colonne + ")"; }

        @Override
        public String debutHeure(String colonne) { return "date_trunc('hour', " + colonne + ")"; }

        @Override
        public String identifiantLigne() { return "ctid"; }

        /** Compter 20 millions de lignes prend plus d'une seconde : n_live_tup est tenu à jour à chaque écriture. */
        @Override
        public String compterLignes(String table) {
            return "SELECT COALESCE((SELECT n_live_tup FROM pg_stat_user_tables WHERE relname = '" + table
                    + "' AND schemaname = current_schema()), 0) AS n";
        }

        @Override
        public String tailleSurDisque() {
            return "SELECT pg_total_relation_size('mesure') + pg_total_relation_size('mesure_bloc')"
                    + " + pg_total_relation_size('mesure_minute') + pg_total_relation_size('mesure_heure')"
                    + " + pg_total_relation_size('alerte_contexte') + pg_total_relation_size('bilan_sejour') AS n";
        }

        @Override
        public String reecrireTable(String table) { return "VACUUM FULL " + table; }

        /** Mesuré par scripts/banc-stockage.sql (D-23) : table + index, après VACUUM. */
        @Override
        public long octetsParLigne(com.medmon.persistance.NiveauDetail niveau) {
            return switch (niveau) {
                case BRUTES -> OCTETS_BRUTE;
                case MINUTE -> OCTETS_MINUTE;
                case HEURE -> OCTETS_HEURE;
            };
        }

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
