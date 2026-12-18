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

    protected FabriqueJdbc(PoolConnexions pool, Dialecte dialecte) {
        this.pool = pool;
        this.dialecte = dialecte;
        this.mesures = new JdbcMesureRepository(pool, dialecte);
        this.alertes = new JdbcAlerteRepository(pool, dialecte);
        this.traces = new JdbcTraceRepository(pool, dialecte);
    }

    /** Exécute le script de schéma, instruction par instruction (idempotent : CREATE ... IF NOT EXISTS). */
    @Override
    public void initialiserSchema() {
        String script = lireScript(dialecte.scriptSchema());
        pool.avecConnexion("initialiser le schéma", c -> {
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
            return null;
        });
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
    public void close() { pool.close(); }
}
