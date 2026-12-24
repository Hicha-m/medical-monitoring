package com.medmon.persistance.jdbc;

import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.FabriqueRepositories;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.PersistanceException;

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

    /** Amène le schéma à la dernière version (ADR 0034), sans rien faire s'il y est déjà. */
    @Override
    public void initialiserSchema() {
        new Migrations(dialecte.dossierMigrations(), Migrations.LISTE).appliquer(pool, dialecte);
        pool.avecConnexion("écrire les libellés des paramètres", c -> {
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

    Dialecte dialecte() { return dialecte; }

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
