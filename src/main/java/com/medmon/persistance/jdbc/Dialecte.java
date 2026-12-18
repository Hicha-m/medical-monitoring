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
}
