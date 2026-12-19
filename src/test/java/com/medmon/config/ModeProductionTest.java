package com.medmon.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModeProductionTest {

    private static Configuration avec(String... clesValeurs) {
        Configuration defaut = Configuration.charger(null);
        java.util.Properties p = new java.util.Properties();
        p.putAll(defaut.proprietes());
        for (int i = 0; i < clesValeurs.length; i += 2) p.setProperty(clesValeurs[i], clesValeurs[i + 1]);
        return Configuration.depuis(p);
    }

    @Test
    void developpementAccepteLesValeursParDefaut() {
        assertEquals(List.of(), avec().valider());
    }

    @Test
    void productionRefuseLesMotsDePasseParDefautEtUneSecuriteDegradee() {
        List<String> erreurs = avec("securite.mode", "production", "web.connexion", "desactivee").valider();
        assertTrue(erreurs.stream().anyMatch(e -> e.startsWith("tls.keystore.motdepasse")), erreurs.toString());
        assertTrue(erreurs.stream().anyMatch(e -> e.startsWith("db.motdepasse")), erreurs.toString());
        assertTrue(erreurs.stream().anyMatch(e -> e.startsWith("web.connexion")), erreurs.toString());
    }

    @Test
    void productionAccepteUneConfigurationSure() {
        assertEquals(List.of(), avec("securite.mode", "production",
                "tls.keystore.motdepasse", "x8!Kp2", "tls.truststore.motdepasse", "y7#Lq3",
                "db.motdepasse", "z6$Mr4").valider());
    }
}
