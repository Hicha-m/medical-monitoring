package com.medmon.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class DiagnosticTest {
    private static final Instant T = Instant.parse("2027-01-07T08:00:00Z");
    private boolean base = true;
    private long appareils = 6, alertes = 0, mesures = 0;

    private String etat(Path sauvegarde, Instant certificat) {
        Diagnostic d = new Diagnostic(() -> base, () -> appareils, () -> alertes, () -> mesures, 100, certificat, sauvegarde,
                Duration.ofHours(26), Clock.fixed(T, ZoneOffset.UTC));
        d.executer();
        return d.json();
    }

    @Test
    void toutVaBien() {
        assertEquals("\"statut\":\"OK\",\"problemes\":[]", etat(null, T.plus(Duration.ofDays(300))));
    }

    @Test
    void basePerdueEstUnePanneLeResteDemandeUneIntervention() {
        appareils = 0; alertes = 1; mesures = 101;
        assertEquals("\"statut\":\"DEGRADE\",\"problemes\":[\"ALERTES_NON_ENREGISTREES\",\"ECRITURE_EN_RETARD\",\"AUCUN_APPAREIL\","
                + "\"CERTIFICAT_EXPIRE_BIENTOT\"]", etat(null, T.plus(Duration.ofDays(10))));
        base = false;
        assertTrue(etat(null, null).startsWith("\"statut\":\"PANNE\",\"problemes\":[\"BASE_INJOIGNABLE\""));
    }

    @Test
    void sauvegardes(@TempDir Path d) throws Exception {
        Path f = d.resolve("etat.properties");
        assertTrue(etat(f, null).contains("SAUVEGARDE_ABSENTE"));
        Files.writeString(f, "date=2027-01-07T03:00:00Z\ndernierEssai=reussi\n");
        assertEquals("\"statut\":\"OK\",\"problemes\":[],\"derniereSauvegardeHeures\":5", etat(f, null));
        Files.writeString(f, "date=2027-01-05T03:00:00Z\ndernierEssai=echec\n");
        String r = etat(f, null);
        assertTrue(r.contains("SAUVEGARDE_ANCIENNE") && r.contains("SAUVEGARDE_EN_ECHEC"), r);
    }
}
