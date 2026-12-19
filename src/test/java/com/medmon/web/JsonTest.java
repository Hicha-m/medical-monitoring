package com.medmon.web;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JsonTest {
    @Test
    void echappeLesCaracteresSpeciaux() {
        assertEquals("\"a\\\"b\\\\c\"", Json.texte("a\"b\\c"));
        assertEquals("\"l1\\nl2\\r\\t\"", Json.texte("l1\nl2\r\t"));
        assertEquals("\"\\b\\f\\u0001\\u001f\"", Json.texte("\b\f\u0001\u001f"));
        assertEquals("\"\\u003c/script>\"", Json.texte("</script>"));
        assertEquals("\"\\u2028\\u2029\"", Json.texte("\u2028\u2029"));
        assertEquals("\"Fréquence cardiaque é€\"", Json.texte("Fréquence cardiaque é€"));
        assertEquals("null", Json.texte(null));
        assertEquals("\"\"", Json.texte(""));
    }

    @Test
    void ecritLesNombres() {
        assertEquals("72", Json.nombre(72.0));
        assertEquals("72.5", Json.nombre(72.5));
        assertEquals("-3", Json.nombre(-3));
        assertEquals("null", Json.nombre(Double.NaN));
        assertEquals("null", Json.nombre(Double.POSITIVE_INFINITY));
    }

    @Test
    void ecritUneMesure() {
        Mesure m = new Mesure("APP-101", "PAT-001", "101", TypeParametre.FREQUENCE_CARDIAQUE, 72.5,
                Instant.ofEpochMilli(1766080000000L));
        assertEquals("{\"appareilId\":\"APP-101\",\"patientId\":\"PAT-001\",\"chambre\":\"101\","
                + "\"type\":\"FREQUENCE_CARDIAQUE\",\"libelle\":\"Fréquence cardiaque\",\"unite\":\"bpm\","
                + "\"valeur\":72.5,\"horodatage\":1766080000000}", Json.mesure(m));
    }

    @Test
    void ecritUneAlerteActiveEtFermee() {
        Alerte a = new Alerte(7L, "PAT-\"1", "101", TypeParametre.FREQUENCE_CARDIAQUE, NiveauAlerte.HAUTE,
                130, Instant.ofEpochMilli(1000), null);
        assertEquals("{\"id\":7,\"patientId\":\"PAT-\\\"1\",\"chambre\":\"101\",\"type\":\"FREQUENCE_CARDIAQUE\","
                + "\"libelle\":\"Fréquence cardiaque\",\"unite\":\"bpm\",\"niveau\":\"HAUTE\",\"gravite\":\"AVERTISSEMENT\","
                + "\"valeurDeclenchement\":130,\"debut\":1000,\"fin\":null}", Json.alerte(a));
        String fermee = Json.alerte(a.fermee(Instant.ofEpochMilli(5000)));
        assertEquals(true, fermee.endsWith("\"debut\":1000,\"fin\":5000}"));
    }

    @Test
    void ecritDesTableaux() {
        assertEquals("[]", Json.alertes(List.of()));
        assertEquals("[\"a\",\"b\"]", Json.tableau(List.of("a", "b"), Json::texte));
    }
}
