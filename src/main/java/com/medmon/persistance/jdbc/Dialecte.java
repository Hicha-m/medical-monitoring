package com.medmon.persistance.jdbc;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

/**
 * Ce qui change d'un SGBD à l'autre pour les repositories JDBC : le script de schéma et le stockage
 * des instants. Tout le reste (requêtes, lots, pool) est commun.
 */
public interface Dialecte {
    /** Chemin du script de schéma dans le classpath (idempotent). */
    String scriptSchema();

    void ecrireInstant(PreparedStatement ps, int index, Instant instant) throws SQLException;

    Instant lireInstant(ResultSet rs, String colonne) throws SQLException;

    /** Expression SQL qui ramène la colonne d'horodatage {@code colonne} au début de sa minute (même type de stockage). */
    String debutMinute(String colonne);
}
