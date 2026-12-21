package com.medmon.persistance.sqlite;

import com.medmon.persistance.ContratChiffrement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;

class ChiffrementSqliteTest {
    @Test
    void identitesChiffreesEtRevocations(@TempDir Path dossier) throws Exception {
        String url = "jdbc:sqlite:" + dossier.resolve("test.db");
        ContratChiffrement.verifier(() -> new SqliteFabrique(url, 4, 10_000), () -> DriverManager.getConnection(url));
    }
}
