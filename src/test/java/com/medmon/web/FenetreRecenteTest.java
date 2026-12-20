package com.medmon.web;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class FenetreRecenteTest {
    private static final Instant T = Instant.ofEpochMilli(1_800_000_000_000L);

    private static Mesure fc(String patient, double valeur, long decalageMs) {
        return new Mesure("APP-" + patient, patient, "1" + patient, TypeParametre.FREQUENCE_CARDIAQUE, valeur,
                T.plusMillis(decalageMs));
    }

    @Test
    void jsonCompactAvecEcartsEtValeursArrondies() {
        FenetreRecente f = new FenetreRecente(Duration.ofSeconds(60));
        f.ajouter(fc("01", 72, 0));
        f.ajouter(fc("01", 73.26, 1000));
        f.ajouter(fc("01", 74, 2500));
        assertEquals("[{\"patientId\":\"01\",\"chambre\":\"101\",\"appareilId\":\"APP-01\",\"type\":\"FREQUENCE_CARDIAQUE\","
                        + "\"libelle\":\"" + TypeParametre.FREQUENCE_CARDIAQUE.libelle() + "\",\"unite\":\""
                        + TypeParametre.FREQUENCE_CARDIAQUE.unite() + "\",\"t0\":" + T.toEpochMilli()
                        + ",\"dt\":[1000,1500],\"v\":[72,73.3,74]}]",
                f.json(T.minusSeconds(1), null));
    }

    @Test
    void neRendQueLesPointsDepuisLInstantDemande() {
        FenetreRecente f = new FenetreRecente(Duration.ofSeconds(60));
        for (int i = 0; i < 10; i++) f.ajouter(fc("01", 70 + i, i * 1000L));
        String json = f.json(T.plusMillis(7000), null);
        assertTrue(json.contains("\"t0\":" + (T.toEpochMilli() + 7000)), json);
        assertTrue(json.contains("\"v\":[77,78,79]"), json);
    }

    @Test
    void oublieLesPointsPlusVieuxQueLaFenetre() {
        FenetreRecente f = new FenetreRecente(Duration.ofSeconds(10));
        for (int i = 0; i <= 30; i++) f.ajouter(fc("01", 70, i * 1000L));
        assertEquals(11, f.points(), "10 s à 1 Hz, bornes comprises");
    }

    @Test
    void uneMesureEnRetardEstRangeeASaPlace() {
        FenetreRecente f = new FenetreRecente(Duration.ofSeconds(60));
        f.ajouter(fc("01", 70, 0));
        f.ajouter(fc("01", 72, 2000));
        f.ajouter(fc("01", 71, 1000));   // arrivée après une reconnexion
        assertTrue(f.json(T.minusSeconds(1), null).contains("\"dt\":[1000,1000],\"v\":[70,71,72]"));
    }

    @Test
    void lesPatientsSortisDisparaissent() {
        FenetreRecente f = new FenetreRecente(Duration.ofSeconds(60));
        f.ajouter(fc("01", 70, 0));
        f.ajouter(fc("02", 80, 0));
        String json = f.json(T.minusSeconds(1), List.of("02"));
        assertFalse(json.contains("\"patientId\":\"01\""), json);
        assertTrue(json.contains("\"patientId\":\"02\""), json);
        assertEquals(1, f.points(), "la série du patient sorti est libérée");
    }

    @Test
    void uneSerieEstBorneeEnNombreDePoints() {
        FenetreRecente f = new FenetreRecente(Duration.ofHours(1));
        for (int i = 0; i < FenetreRecente.POINTS_MAX_PAR_SERIE + 500; i++) f.ajouter(fc("01", 70, i));
        assertEquals(FenetreRecente.POINTS_MAX_PAR_SERIE, f.points());
    }

    @Test
    void vide() {
        assertEquals("[]", new FenetreRecente(Duration.ofSeconds(60)).json(T, Set.of()));
    }
}
