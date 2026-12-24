package com.medmon.persistance.sqlite;

import com.medmon.persistance.jdbc.Dialecte;
import com.medmon.persistance.jdbc.FabriqueJdbc;
import com.medmon.persistance.jdbc.PoolConnexions;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteErrorCode;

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
    /** Octets par ligne, index compris, mesurés sur un fichier compacté (VACUUM), même jeu que banc-stockage.sql (D-23). */
    /** Octets par ligne, index compris. BRUTES = un bloc d'une minute (ADR 0018 : 141 o pour 23 mesures en moyenne). */
    static final long OCTETS_BRUTE = 141, OCTETS_MINUTE = 79, OCTETS_HEURE = 80;

    private static final int ATTENTE_VERROU_MS = 10_000;

    static final Dialecte DIALECTE = new Dialecte() {
        @Override
        public String dossierMigrations() { return "/sql/sqlite/migrations/"; }

        /** BEGIN IMMEDIATE : prend tout de suite le seul droit d'écriture de la base (attente : busy_timeout). */
        @Override
        public void commencerMigration(java.sql.Connection c) throws SQLException {
            c.unwrap(SQLiteConnection.class).setCurrentTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
            c.setAutoCommit(false);
        }

        @Override
        public void finirMigration(java.sql.Connection c) throws SQLException {
            c.setAutoCommit(true);
            c.unwrap(SQLiteConnection.class).setCurrentTransactionMode(SQLiteConfig.TransactionMode.DEFERRED);
        }

        @Override
        public String typeInstant() { return "INTEGER"; }

        @Override
        public String debutMinute(String colonne) { return "((" + colonne + " / 60000000) * 60000000)"; }

        @Override
        public String debutHeure(String colonne) { return "((" + colonne + " / 3600000000) * 3600000000)"; }

        @Override
        public String identifiantLigne() { return "rowid"; }

        @Override
        public String compterLignes(String table) { return "SELECT COUNT(*) AS n FROM " + table; }

        @Override
        public String tailleSurDisque() {
            return "SELECT page_count * page_size AS n FROM pragma_page_count(), pragma_page_size()";
        }

        @Override
        public long octetsParLigne(com.medmon.persistance.NiveauDetail niveau) {
            return switch (niveau) {
                case BRUTES -> OCTETS_BRUTE;
                case MINUTE -> OCTETS_MINUTE;
                case HEURE -> OCTETS_HEURE;
            };
        }

        @Override
        public void ecrireDate(PreparedStatement ps, int index, java.time.LocalDate date) throws SQLException {
            if (date == null) ps.setNull(index, Types.VARCHAR);
            else ps.setString(index, date.toString());
        }

        @Override
        public java.time.LocalDate lireDate(ResultSet rs, String colonne) throws SQLException {
            String s = rs.getString(colonne);
            return s == null ? null : java.time.LocalDate.parse(s);
        }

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
            st.execute("PRAGMA busy_timeout=" + ATTENTE_VERROU_MS);
            passerEnWal(st);
            st.execute("PRAGMA synchronous=" + synchronous);
        }
    }

    /**
     * Sur une base neuve, le passage en WAL demande un verrou exclusif. Si deux programmes le font ensemble, SQLite refuse
     * tout de suite l'un des deux (« database is locked ») sans suivre busy_timeout : on réessaie nous-mêmes.
     */
    private static void passerEnWal(Statement st) throws SQLException {
        long limite = System.nanoTime() + ATTENTE_VERROU_MS * 1_000_000L;
        while (true) {
            try {
                st.execute("PRAGMA journal_mode=WAL");
                return;
            } catch (SQLException e) {
                boolean occupee = (e.getErrorCode() & 0xff) == SQLiteErrorCode.SQLITE_BUSY.code;
                if (!occupee || System.nanoTime() > limite) throw e;
                try {
                    Thread.sleep(20);
                } catch (InterruptedException i) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private static String verifierUrl(String url) {
        if (url == null || !url.startsWith("jdbc:sqlite:")) {
            throw new IllegalArgumentException("URL SQLite attendue (jdbc:sqlite:fichier.db), reçu : " + url);
        }
        return url;
    }
}
