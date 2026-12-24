package com.medmon.reception;

import com.medmon.protocole.NumeroMessage;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** Comptage des mesures perdues d'après les numéros de séquence (ADR 0032). */
class SuiviSequencesTest {
    private static final Instant T = Instant.parse("2026-12-24T20:00:00Z");
    private final SuiviSequences suivi = new SuiviSequences();

    private long recevoir(long demarrage, int sequence) {
        long n = suivi.arrivee("APP-101", new NumeroMessage(demarrage, sequence), T);
        suivi.acceptee("APP-101", "PAT-1", T);
        return n;
    }

    @Test
    void compteLesTrousEtSeulementEux() {
        assertEquals(0, recevoir(1000, 500), "le premier numéro vu sert de départ : on ignore ce qui précède");
        assertEquals(0, recevoir(1000, 501));
        assertEquals(3, recevoir(1000, 505), "502, 503 et 504 manquent");
        assertEquals(0, recevoir(1000, 505), "doublon");
        assertEquals(0, recevoir(1000, 503), "numéro déjà passé");
        assertEquals(0, recevoir(1000, 506));
        var l = suivi.deLAppareil("APP-101").orElseThrow();
        assertEquals(3, l.perdues());
        assertEquals(T, l.dernierePerte());
        assertEquals(3, suivi.totalPerdues());
    }

    @Test
    void apresLeMaximumLeNumeroRepartDe1() {
        var dernier = new NumeroMessage(1000, NumeroMessage.MAX);
        assertEquals(1, dernier.plus(1).sequence());
        recevoir(1000, NumeroMessage.MAX - 1);
        assertEquals(0, recevoir(1000, NumeroMessage.MAX));
        assertEquals(0, recevoir(1000, 1), "retour à 1 sans perte");
        recevoir(1000, 2);
        assertEquals(0, suivi.totalPerdues());

        SuiviSequences autre = new SuiviSequences();
        autre.arrivee("APP-101", new NumeroMessage(1000, NumeroMessage.MAX - 1), T);
        assertEquals(3, autre.arrivee("APP-101", new NumeroMessage(1000, 3), T), "MAX, 1 et 2 perdus pendant le retour à 1");
    }

    @Test
    void unMoniteurRedemarreRepartDe1SansFaussePerte() {
        recevoir(1000, 5000);
        assertEquals(0, recevoir(2000, 1));
        assertEquals(0, recevoir(2000, 2));
        assertEquals(0, recevoir(1000, 5001), "reste de l'ancienne connexion");
        assertEquals(0, recevoir(2000, 3));
        assertEquals(4, recevoir(3000, 5), "redémarré, et ses 4 premiers messages ne sont pas arrivés");
    }

    @Test
    void unNouveauPatientRepartDeZero() {
        recevoir(1000, 1);
        recevoir(1000, 4);
        assertEquals(2, suivi.duPatient("PAT-1").orElseThrow().perdues());
        suivi.arrivee("APP-101", new NumeroMessage(1000, 5), T);
        suivi.acceptee("APP-101", "PAT-2", T);
        var l = suivi.duPatient("PAT-2").orElseThrow();
        assertEquals(0, l.perdues());
        assertEquals(1, l.recues());
        assertTrue(suivi.duPatient("PAT-1").isEmpty());
        assertEquals(2, suivi.totalPerdues(), "le total du poste reste");
    }

    @Test
    void apresUnTransfertCEstLeNouveauMoniteurQuiCompte() {
        recevoir(1000, 1);
        recevoir(1000, 9);
        suivi.arrivee("APP-102", new NumeroMessage(1000, 1), T.plusSeconds(1));
        suivi.acceptee("APP-102", "PAT-1", T.plusSeconds(1));
        assertEquals("APP-102", suivi.duPatient("PAT-1").orElseThrow().appareilId());
    }

    @Test
    void unMoniteurSansNumeroNEstPasSuivi() {
        suivi.acceptee("APP-103", "PAT-3", T);
        assertTrue(suivi.duPatient("PAT-3").isEmpty());
        assertTrue(suivi.deLAppareil("APP-103").isEmpty());
    }
}
