package com.medmon.traitement;

import com.medmon.modele.Alerte;
import com.medmon.modele.Gravite;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Règles contre les fausses alertes : délai de confirmation, hystérésis, délai de retour, gravité. */
class FaussesAlertesTest {
    private static final TypeParametre FC = TypeParametre.FREQUENCE_CARDIAQUE;
    private static final Seuil SEUIL = new Seuil(FC, 60, 100, 40, 150);
    /** 10 s pour confirmer un avertissement, 3 s pour une valeur critique, 5 s de retour, marge de 3 bpm. */
    private static final ReglesAlerte REGLES = new ReglesAlerte(Duration.ofSeconds(10), Duration.ofSeconds(3),
            Duration.ofSeconds(5), Map.of(FC, 3.0), Duration.ZERO);

    private final MoteurAlertes moteur = new MoteurAlertes(Map.of(FC, SEUIL), REGLES);
    private final List<Alerte> ouvertes = new ArrayList<>();
    private final List<Alerte> fermees = new ArrayList<>();

    /** Envoie une mesure par seconde à partir de la seconde {@code debut}. */
    private void envoyer(int debut, double... valeurs) {
        for (int i = 0; i < valeurs.length; i++) {
            Mesure m = new Mesure("APP-1", "P1", "101", FC, valeurs[i], Instant.ofEpochSecond(debut + i));
            ResultatEvaluation r = moteur.evaluer(m);
            r.alerteFermee().ifPresent(fermees::add);
            r.alerteOuverte().ifPresent(ouvertes::add);
        }
    }

    private static double[] repeter(double v, int n) {
        double[] t = new double[n];
        java.util.Arrays.fill(t, v);
        return t;
    }

    @Test
    void picPassagerNeLeveAucuneAlerte() {
        envoyer(0, 80, 112, 118, 109, 85, 80);   // 3 s au-dessus de 100 puis retour
        assertTrue(ouvertes.isEmpty(), "un pic de 3 s ne doit pas sonner");
    }

    @Test
    void episodeDurableOuvreUneAlerteDatéeDuDebutDeLEpisode() {
        envoyer(0, 80);
        envoyer(1, repeter(110, 11));            // de t=1 à t=11
        assertEquals(1, ouvertes.size());
        Alerte a = ouvertes.get(0);
        assertEquals(NiveauAlerte.HAUTE, a.niveau());
        assertEquals(Gravite.AVERTISSEMENT, a.gravite());
        assertEquals(Instant.ofEpochSecond(1), a.debut(), "le début est celui de l'épisode, pas de la confirmation");
    }

    @Test
    void valeurCritiqueConfirmeePlusVite() {
        envoyer(0, 160, 165, 170, 168);          // 3 s au-dessus de 150
        assertEquals(1, ouvertes.size());
        assertEquals(Gravite.CRITIQUE, ouvertes.get(0).gravite());
        assertEquals(Instant.ofEpochSecond(0), ouvertes.get(0).debut());
    }

    @Test
    void oscillationAutourDuSeuilNeFaitPasClignoterLAlerte() {
        envoyer(0, repeter(110, 11));            // alerte ouverte
        assertEquals(1, ouvertes.size());
        // La FC oscille entre 99 et 101 pendant une minute : sous la marge de 3 bpm, l'alerte reste ouverte.
        for (int i = 0; i < 60; i++) envoyer(11 + i, i % 2 == 0 ? 99 : 101);
        assertEquals(1, ouvertes.size(), "aucune nouvelle alerte");
        assertTrue(fermees.isEmpty(), "aucune fermeture pendant l'oscillation");
    }

    @Test
    void fermetureApresRetourDurableAuDelaDeLaMarge() {
        envoyer(0, repeter(110, 11));
        envoyer(11, 90, 90, 90, 90);             // 3 s de retour : pas encore
        assertTrue(fermees.isEmpty());
        envoyer(15, 90, 90);                     // 5 s de retour
        assertEquals(1, fermees.size());
        assertEquals(Instant.ofEpochSecond(11), fermees.get(0).fin(), "la fin est l'instant du retour");
    }

    @Test
    void aggravationEnCritiqueSansNouveauDelai() {
        envoyer(0, repeter(110, 11));
        envoyer(11, 160);
        assertEquals(2, ouvertes.size());
        assertEquals(Gravite.CRITIQUE, ouvertes.get(1).gravite());
        assertEquals(ouvertes.get(0).debut(), ouvertes.get(1).debut());
        assertEquals(1, fermees.size(), "l'avertissement est remplacé par l'alerte critique");
    }

    @Test
    void comparaisonSansEtAvecRegles() {
        // Même scénario bruité pour les deux moteurs : FC autour de 100 pendant 10 minutes.
        MoteurAlertes brut = new MoteurAlertes(Map.of(FC, SEUIL));
        java.util.Random hasard = new java.util.Random(42);
        int alertesBrutes = 0;
        for (int t = 0; t < 600; t++) {
            double v = 100 + hasard.nextGaussian() * 2;
            if (brut.evaluer(new Mesure("A", "P2", "1", FC, v, Instant.ofEpochSecond(t))).alerteOuverte().isPresent()) {
                alertesBrutes++;
            }
            envoyer(t, v);
        }
        assertTrue(alertesBrutes > 50, "sans règles, des dizaines d'alertes : " + alertesBrutes);
        assertTrue(ouvertes.size() <= 3, "avec les règles, quelques alertes au plus : " + ouvertes.size());
    }

    @Test
    void signalPerduPuisRetabli() {
        Alerte perdue = moteur.signalPerdu("P1", "101", FC, Instant.ofEpochSecond(5), 72).orElseThrow();
        assertEquals(NiveauAlerte.SIGNAL_PERDU, perdue.niveau());
        assertTrue(moteur.signalPerdu("P1", "101", FC, Instant.ofEpochSecond(6), 72).isEmpty(), "pas de doublon");
        Alerte fermee = moteur.signalRetabli("P1", FC, Instant.ofEpochSecond(30)).orElseThrow();
        assertEquals(Instant.ofEpochSecond(30), fermee.fin());
        assertTrue(moteur.signalRetabli("P1", FC, Instant.ofEpochSecond(31)).isEmpty());
    }
}
