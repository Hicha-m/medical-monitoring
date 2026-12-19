package com.medmon.simulateur.scenario;

import com.medmon.modele.TypeParametre;
import com.medmon.simulateur.regie.CatalogueScenarios;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LangageScenarioTest {

    @Test
    void lit_instants_absolus_relatifs_et_composes() throws Exception {
        Scenario s = LangageScenario.lire("t", """
                @titre Essai
                @categorie urgence
                @attendu une alerte
                # commentaire
                0      FC 140 en 30s
                +5s    SPO2 88
                1m30s  tout auto en 10s
                FR coupe
                500ms  note départ
                """);
        assertEquals("Essai", s.titre());
        assertEquals("urgence", s.categorie());
        assertEquals("une alerte", s.attendu());
        List<Long> instants = s.etapes().stream().map(Scenario.Etape::instantMs).toList();
        assertEquals(List.of(0L, 500L, 5000L, 90_000L, 90_000L), instants, "triées, l'étape sans instant suit la précédente");
        assertEquals(new Action.Consigne(TypeParametre.FREQUENCE_CARDIAQUE, 140, false, 30_000), s.etapes().get(0).action());
        assertEquals(new Action.Capteur(TypeParametre.FREQUENCE_RESPIRATOIRE, true), s.etapes().get(4).action());
        assertEquals(100_000, s.dureeMs(), "rampe de la dernière étape comprise");
    }

    @Test
    void toutes_les_actions() throws Exception {
        Scenario s = LangageScenario.lire("t", """
                FC +20 en 1m
                FC -10
                PA 80/45 en 2m
                PA auto
                TEMP 39,5
                SPO2 auto en 5s
                FC episode haut
                FC brut 500
                FC retabli
                silence
                reprise
                reseau coupe 20s
                reseau coupe
                reseau retabli
                ligne invalide
                rafale 50
                horloge +2m
                horloge -30s
                horloge 0
                usurpe patient PAT-002
                usurpe appareil APP-999
                anomalies 0.02
                normal en 10s
                tout coupe
                """);
        var a = s.etapes().stream().map(Scenario.Etape::action).toList();
        assertEquals(new Action.Consigne(TypeParametre.FREQUENCE_CARDIAQUE, 20, true, 60_000), a.get(0));
        assertEquals(new Action.Consigne(TypeParametre.FREQUENCE_CARDIAQUE, -10, true, 0), a.get(1));
        assertEquals(new Action.Consigne(TypeParametre.PRESSION_SYSTOLIQUE, 80, false, 120_000), a.get(2));
        assertEquals(new Action.Consigne(TypeParametre.PRESSION_DIASTOLIQUE, 45, false, 120_000), a.get(3));
        assertEquals(new Action.Consigne(TypeParametre.TEMPERATURE, 39.5, false, 0), a.get(6), "virgule décimale acceptée");
        assertEquals(new Action.Reseau(true, 20_000L), a.get(13));
        assertEquals(new Action.Reseau(true, null), a.get(14));
        assertEquals(new Action.Horloge(-30_000), a.get(19));
        assertEquals(new Action.UsurpePatient("PAT-002"), a.get(21));
        assertEquals(new Action.Reinitialiser(10_000), a.get(24));
        assertEquals(new Action.Capteur(null, true), a.get(25));
    }

    @Test
    void signale_toutes_les_erreurs_avec_leur_ligne() {
        var e = assertThrows(LangageScenario.ErreurScenario.class, () -> LangageScenario.lire("t", """
                0 FC 140 en trente
                XYZ 12
                rafale 100000
                FC 9999
                usurpe patient <script>
                @inconnue x
                """));
        assertEquals(6, e.erreurs().size(), e.getMessage());
        assertTrue(e.erreurs().get(0).startsWith("ligne 1"));
        assertTrue(e.erreurs().get(1).contains("XYZ"));
        assertTrue(e.erreurs().get(3).contains("brut"), "propose « brut » pour une valeur impossible volontaire");
    }

    @Test
    void refuse_un_scenario_vide_ou_trop_long() {
        assertThrows(LangageScenario.ErreurScenario.class, () -> LangageScenario.lire("t", "# rien\n"));
        assertThrows(LangageScenario.ErreurScenario.class, () -> LangageScenario.lire("t", "25h FC 80"));
    }

    @Test
    void durees() {
        assertEquals(30_000, LangageScenario.duree("30"));
        assertEquals(500, LangageScenario.duree("500ms"));
        assertEquals(90_000, LangageScenario.duree("1m30s"));
        assertEquals(120_000, LangageScenario.duree("2min"));
        assertEquals(3_600_000, LangageScenario.duree("1h"));
        assertEquals(1_500, LangageScenario.duree("1.5s"));
    }

    @Test
    void tous_les_scenarios_livres_sont_valides() {
        CatalogueScenarios c = new CatalogueScenarios(null);
        assertEquals(29, c.tous().size(), "un fichier du catalogue est invalide (voir le journal)");
        for (Scenario s : c.tous()) {
            assertFalse(s.attendu().isBlank(), s.id() + " : @attendu manquant (c'est le critère de test)");
            assertFalse(s.description().isBlank(), s.id() + " : @description manquante");
        }
    }
}
