package com.medmon.persistance.jdbc;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

/**
 * Ce qui change d'un SGBD à l'autre pour les repositories JDBC : les scripts du schéma et le stockage
 * des instants. Tout le reste (requêtes, lots, pool) est commun.
 */
public interface Dialecte {
    /** Dossier des migrations du schéma dans le classpath (voir {@link Migrations}). */
    String dossierMigrations();

    /**
     * Ouvre une transaction que deux programmes ne peuvent pas avoir en même temps sur la même base : le second attend
     * que le premier ait fini de migrer. Rendue par commit ou rollback, puis {@link #finirMigration}.
     */
    void commencerMigration(java.sql.Connection c) throws SQLException;

    /** Remet la connexion dans l'état attendu par le pool, après commit ou rollback. */
    default void finirMigration(java.sql.Connection c) throws SQLException { c.setAutoCommit(true); }

    /** Type SQL d'une colonne d'horodatage. */
    String typeInstant();

    void ecrireInstant(PreparedStatement ps, int index, Instant instant) throws SQLException;

    Instant lireInstant(ResultSet rs, String colonne) throws SQLException;

    /** Expression SQL qui ramène la colonne d'horodatage {@code colonne} au début de sa minute (même type de stockage). */
    String debutMinute(String colonne);

    /** Expression SQL qui ramène l'instant {@code colonne} au début de son heure. */
    String debutHeure(String colonne);

    /** Identifiant physique d'une ligne, pour supprimer par lots une table sans clé (ctid, rowid). */
    String identifiantLigne();

    /**
     * Requête renvoyant le nombre de lignes de la table (colonne « n ») : exacte, ou estimation du SGBD si
     * compter coûte cher (PostgreSQL : statistiques mises à jour à chaque écriture).
     */
    String compterLignes(String table);

    /** Requête renvoyant la taille sur disque des tables de mesures, index compris (colonne « n »), ou null. */
    default String tailleSurDisque() { return null; }

    /** Instruction qui réécrit une petite table et efface ses anciennes versions de lignes, ou null si sans objet. */
    default String reecrireTable(String table) { return null; }

    /** Octets par ligne d'un niveau de détail, index compris (mesurés, voir docs/decisions.md D-23). */
    long octetsParLigne(com.medmon.persistance.NiveauDetail niveau);

    default void ecrireDate(PreparedStatement ps, int index, java.time.LocalDate date) throws SQLException {
        if (date == null) ps.setNull(index, java.sql.Types.DATE);
        else ps.setObject(index, date);
    }

    default java.time.LocalDate lireDate(ResultSet rs, String colonne) throws SQLException {
        return rs.getObject(colonne, java.time.LocalDate.class);
    }
}
