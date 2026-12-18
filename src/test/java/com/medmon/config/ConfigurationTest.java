package com.medmon.config;

import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class ConfigurationTest {

    private static Configuration avec(String... clesValeurs) {
        Properties p = Configuration.charger(null).proprietes();
        for (int i = 0; i < clesValeurs.length; i += 2) p.setProperty(clesValeurs[i], clesValeurs[i + 1]);
        return Configuration.depuis(p);
    }

    @Test
    void laConfigurationLivreeEstValide() {
        assertEquals(java.util.List.of(), Configuration.charger(null).valider());
    }

    @Test
    void listeToutesLesErreursDUnCoup() {
        Configuration c = avec("web.port", "70000", "db.pool.taille", "0", "db.ecriture.mode", "parfois");
        var erreurs = c.valider();
        assertEquals(3, erreurs.size(), erreurs.toString());
        ConfigurationInvalideException e = assertThrows(ConfigurationInvalideException.class, c::verifiee);
        assertTrue(e.getMessage().contains("web.port") && e.getMessage().contains("db.pool.taille"));
    }

    @Test
    void refuseUnSeuilInverse() {
        Configuration c = avec("seuil.FREQUENCE_CARDIAQUE.min", "120", "seuil.FREQUENCE_CARDIAQUE.max", "60");
        assertThrows(ConfigurationInvalideException.class, c::seuils);
    }

    @Test
    void refuseUnSeuilIncomplet() {
        Properties p = Configuration.charger(null).proprietes();
        p.remove("seuil.FREQUENCE_CARDIAQUE.max");
        assertThrows(ConfigurationInvalideException.class, () -> Configuration.depuis(p).seuils());
    }

    @Test
    void lesSeuilsSontLus() {
        var s = Configuration.charger(null).seuils().get(TypeParametre.FREQUENCE_CARDIAQUE);
        assertEquals(60, s.min());
        assertEquals(100, s.max());
    }

    @Test
    void entierNonNumeriqueDonneUnMessageClair() {
        var e = assertThrows(ConfigurationInvalideException.class, () -> avec("web.port", "huit").entier("web.port"));
        assertTrue(e.getMessage().contains("huit"));
    }

    @Test
    void fichierExterneIntrouvableEstSignale() {
        assertThrows(ConfigurationInvalideException.class, () -> Configuration.charger(Path.of("n-existe-pas.properties")));
    }

    @Test
    void nomDeLaVariableDEnvironnement() {
        assertEquals("MEDMON_DB_POOL_TAILLE", Configuration.variableEnvironnement("db.pool.taille"));
    }
}
