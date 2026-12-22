package com.medmon.persistance.jdbc;

import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.FabriqueRepositories;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.PersistanceException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Statement;

/**
 * Fabrique commune aux SGBD accédés en JDBC : un pool, un dialecte, les deux repositories.
 * Les sous-classes (PostgreSQL, SQLite) ne fournissent que l'URL, le dialecte et les réglages de connexion.
 * Le constructeur n'ouvre aucune connexion.
 */
public abstract class FabriqueJdbc implements FabriqueRepositories {
    private final PoolConnexions pool;
    private final Dialecte dialecte;
    private final JdbcMesureRepository mesures;
    private final JdbcAlerteRepository alertes;
    private final JdbcTraceRepository traces;
    private final JdbcSejourRepository sejours;
    private final JdbcRevocationRepository revocations;
    private final JdbcReglageSeuilRepository reglagesSeuils;

    protected FabriqueJdbc(PoolConnexions pool, Dialecte dialecte) {
        this.pool = pool;
        this.dialecte = dialecte;
        this.mesures = new JdbcMesureRepository(pool, dialecte);
        this.alertes = new JdbcAlerteRepository(pool, dialecte);
        this.traces = new JdbcTraceRepository(pool, dialecte);
        this.sejours = new JdbcSejourRepository(pool, dialecte);
        this.revocations = new JdbcRevocationRepository(pool, dialecte);
        this.reglagesSeuils = new JdbcReglageSeuilRepository(pool, dialecte);
    }

    /** Chiffre les identités des patients en base (ADR 0021). À appeler avant {@link #initialiserSchema()}. */
    public void utiliserChiffrement(com.medmon.securite.ChiffreurDonnees chiffreur) {
        sejours.utiliserChiffrement(chiffreur);
    }

    /** Exécute le script de schéma, instruction par instruction (idempotent : CREATE ... IF NOT EXISTS). */
    @Override
    public void initialiserSchema() {
        String script = lireScript(dialecte.scriptSchema());
        pool.avecConnexion("initialiser le schéma", c -> {
            migrerFormatCompact(c);
            try (Statement st = c.createStatement()) {
                for (String instruction : instructions(script)) {
                    try {
                        st.execute(instruction);
                    } catch (java.sql.SQLException e) {
                        // Migration d'une base existante : SQLite n'a pas « ADD COLUMN IF NOT EXISTS ».
                        boolean dejaFaite = instruction.startsWith("ALTER TABLE")
                                && String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("duplicate column");
                        if (!dejaFaite) throw e;
                    }
                }
            }
            // Libellés des codes de paramètres (table de référence pour lire la base à la main).
            try (java.sql.PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO type_parametre (code, nom, unite) VALUES (?, ?, ?) ON CONFLICT (code) DO NOTHING")) {
                for (com.medmon.modele.TypeParametre t : com.medmon.modele.TypeParametre.values()) {
                    ps.setShort(1, t.code());
                    ps.setString(2, t.name());
                    ps.setString(3, t.unite());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return null;
        });
        int chiffres = sejours.preparerChiffrement();
        if (chiffres > 0) {
            System.getLogger(FabriqueJdbc.class.getName()).log(System.Logger.Level.INFO,
                    "Identités de " + chiffres + " patients chiffrées (elles étaient en clair)");
        }
    }

    /**
     * Bases créées avant le format compact (ADR 0016) : les tables {@code mesure} et {@code mesure_minute} avaient une
     * colonne {@code chambre}. Elles sont renommées en {@code *_v1} (rien n'est supprimé) et le script recrée les
     * nouvelles. Les anciennes se suppriment à la main une fois vérifiées : {@code DROP TABLE mesure_v1}.
     */
    static void migrerFormatCompact(java.sql.Connection c) throws java.sql.SQLException {
        for (String table : new String[]{"mesure", "mesure_minute"}) {
            boolean ancienFormat;
            try (java.sql.ResultSet rs = c.getMetaData().getColumns(null, null, table, "chambre")) {
                ancienFormat = rs.next();
            }
            if (!ancienFormat) continue;
            try (Statement st = c.createStatement()) {
                st.execute("ALTER TABLE " + table + " RENAME TO " + table + "_v1");
                if (c.getMetaData().getDatabaseProductName().toLowerCase(java.util.Locale.ROOT).contains("postgres")
                        && table.equals("mesure_minute")) {
                    // Le nom de la clé primaire resterait pris par l'ancienne table.
                    st.execute("ALTER TABLE mesure_minute_v1 RENAME CONSTRAINT mesure_minute_pkey TO mesure_minute_v1_pkey");
                }
            }
            System.getLogger(FabriqueJdbc.class.getName()).log(System.Logger.Level.WARNING,
                    "Ancien format de la table " + table + " : renommée en " + table + "_v1 (données conservées, "
                            + "à supprimer avec DROP TABLE " + table + "_v1 une fois vérifiées)");
        }
    }

    /** Découpe un script SQL simple (sans ';' dans les chaînes) et retire les commentaires « -- ». */
    static java.util.List<String> instructions(String script) {
        StringBuilder sansCommentaires = new StringBuilder();
        for (String ligne : script.split("\n")) {
            int i = ligne.indexOf("--");
            sansCommentaires.append(i >= 0 ? ligne.substring(0, i) : ligne).append('\n');
        }
        java.util.List<String> resultat = new java.util.ArrayList<>();
        for (String s : sansCommentaires.toString().split(";")) {
            if (!s.isBlank()) resultat.add(s.strip());
        }
        return resultat;
    }

    private static String lireScript(String chemin) {
        try (InputStream in = FabriqueJdbc.class.getResourceAsStream(chemin)) {
            if (in == null) throw new PersistanceException("script introuvable dans le classpath : " + chemin);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new PersistanceException("script illisible : " + chemin, e);
        }
    }

    /** Accès direct au pool (bancs d'essai, maintenance). */
    public PoolConnexions pool() { return pool; }

    @Override
    public MesureRepository mesures() { return mesures; }

    @Override
    public AlerteRepository alertes() { return alertes; }

    @Override
    public com.medmon.persistance.TraceRepository traces() { return traces; }

    @Override
    public com.medmon.persistance.SejourRepository sejours() { return sejours; }

    @Override
    public com.medmon.persistance.RevocationRepository revocations() { return revocations; }

    @Override
    public com.medmon.persistance.ReglageSeuilRepository reglagesSeuils() { return reglagesSeuils; }

    @Override
    public boolean joignable() {
        try {
            return pool.avecConnexion("vérifier la base", c -> {
                try (Statement st = c.createStatement()) { return st.execute("SELECT 1"); }
            });
        } catch (PersistanceException e) {
            return false;
        }
    }

    @Override
    public void close() { pool.close(); }
}
