package com.medmon.simulateur.regie;

import com.medmon.modele.TypeParametre;
import com.medmon.simulateur.AppareilSimule;
import com.medmon.simulateur.Simulateur;
import com.medmon.simulateur.scenario.LangageScenario;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class MoteurScenariosTest {
    private final JournalRegie journal = new JournalRegie();
    private final MoteurScenarios moteur = new MoteurScenarios(journal);

    @AfterEach
    void fermer() { moteur.close(); }

    /** Appareil non lancé (aucune connexion) : on observe son état de commande. */
    static AppareilSimule appareil(int n) throws Exception {
        javax.net.ssl.SSLContext tls = javax.net.ssl.SSLContext.getDefault();
        Map<TypeParametre, Duration> periodes = new java.util.LinkedHashMap<>();
        for (TypeParametre t : TypeParametre.values()) periodes.put(t, Duration.ofSeconds(1));
        return Simulateur.creerAppareils(id -> tls, "localhost", 1, 1, n, periodes, Duration.ofSeconds(1), 0, new Random(n))
                .get(0);
    }

    @Test
    void joue_les_etapes_dans_l_ordre_et_termine() throws Exception {
        AppareilSimule a = appareil(1), b = appareil(2);
        var s = LangageScenario.lire("t", """
                0      FC 150
                0      SPO2 coupe
                200ms  silence
                400ms  horloge +1m
                """);
        var ex = moteur.lancer(s, List.of(a, b), "admin");
        Thread.sleep(800);
        assertEquals(MoteurScenarios.Etat.TERMINE, ex.etat());
        assertEquals(4, ex.etapesFaites());
        for (AppareilSimule x : List.of(a, b)) {
            assertEquals(150, x.pilote(TypeParametre.FREQUENCE_CARDIAQUE).orElseThrow().cible());
            assertTrue(x.parametresCoupes().contains(TypeParametre.SATURATION_OXYGENE));
            assertTrue(x.silencieux());
            assertEquals(60_000, x.decalageHorlogeMs());
        }
        assertTrue(journal.depuis(0).stream().anyMatch(e -> e.texte().contains("FC → 150") && e.qui().equals("admin")));
    }

    @Test
    void reste_en_cours_jusqu_a_la_fin_de_la_derniere_rampe() throws Exception {
        var ex = moteur.lancer(LangageScenario.lire("t", "0 FC 120 en 600ms"), List.of(appareil(1)), "admin");
        Thread.sleep(200);
        assertEquals(MoteurScenarios.Etat.EN_COURS, ex.etat(), "la rampe agit encore");
        Thread.sleep(700);
        assertEquals(MoteurScenarios.Etat.TERMINE, ex.etat());
    }

    @Test
    void arreter_annule_les_etapes_restantes_et_normalise() throws Exception {
        AppareilSimule a = appareil(1);
        var ex = moteur.lancer(LangageScenario.lire("t", "0 FC 0\n0 reseau coupe\n10s FR 0"), List.of(a), "admin");
        Thread.sleep(200);
        assertTrue(a.reseauCoupeJusqua() > System.currentTimeMillis());
        assertTrue(moteur.arreter(ex.id(), true, 0, "admin"));
        assertEquals(MoteurScenarios.Etat.ARRETE, ex.etat());
        assertEquals(0, a.reseauCoupeJusqua(), "réseau rétabli");
        assertTrue(Double.isNaN(a.pilote(TypeParametre.FREQUENCE_RESPIRATOIRE).orElseThrow().cible()), "étape à 10 s jamais jouée");
    }

    @Test
    void injections_au_format_du_protocole() throws Exception {
        AppareilSimule a = appareil(1);
        moteur.lancer(LangageScenario.lire("t", "usurpe patient PAT-999\nFC brut 400"), List.of(a), "admin");
        Thread.sleep(300);
        // Les lignes attendent la prochaine émission ; on vérifie qu'elles se décodent (sauf la trame corrompue).
        var champ = AppareilSimule.class.getDeclaredField("injections");
        champ.setAccessible(true);
        @SuppressWarnings("unchecked") var file = (java.util.Queue<String>) champ.get(a);
        var m1 = com.medmon.protocole.CodecMessage.decoder(file.poll());
        assertEquals("PAT-999", m1.patientId());
        assertEquals(a.appareilId(), m1.appareilId());
        assertEquals(400, com.medmon.protocole.CodecMessage.decoder(file.poll()).valeur());
    }
}
