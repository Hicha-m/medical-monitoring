package com.medmon.persistance;

import com.medmon.config.Configuration;
import com.medmon.persistance.postgres.PostgresFabrique;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class PersistanceTest {

    private static Configuration config(String type) {
        Properties p = new Properties();
        p.setProperty("db.type", type);
        p.setProperty("db.url", "jdbc:postgresql://localhost:5432/medmon");
        p.setProperty("db.utilisateur", "medmon");
        p.setProperty("db.motdepasse", "medmon");
        return Configuration.depuis(p);
    }

    @Test
    void creeUneFabriquePostgresSansSeConnecter() {
        try (FabriqueRepositories f = Persistance.creer(config(" PostgreSQL "))) {
            assertInstanceOf(PostgresFabrique.class, f);
            assertNotNull(f.mesures());
            assertNotNull(f.alertes());
        }
    }

    @Test
    void refuseUnTypeInconnu() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Persistance.creer(config("oracle")));
        assertTrue(e.getMessage().contains("oracle"), e.getMessage());
    }
}
