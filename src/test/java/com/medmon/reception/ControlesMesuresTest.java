package com.medmon.reception;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Contrôles de vraisemblance : chaque test correspond à une attaque ou une panne de la fiche des menaces. */
class ControlesMesuresTest {
    private static final Instant MAINTENANT = Instant.parse("2026-12-18T12:00:00Z");
    private static final Clock HORLOGE = Clock.fixed(MAINTENANT, ZoneOffset.UTC);
    private final ControlesMesures c = ControlesMesures.PAR_DEFAUT;

    private static Mesure mesure(String appareil, String patient, double valeur, Instant t) {
        return new Mesure(appareil, patient, "101", TypeParametre.FREQUENCE_CARDIAQUE, valeur, t);
    }

    @Test
    void mesureNormaleAcceptee() {
        assertTrue(c.verifier(mesure("APP-1", "PAT-1", 72, MAINTENANT.minusMillis(40)), HORLOGE).isEmpty());
    }

    @Test
    void valeurImpossibleRefusee() {
        assertTrue(c.verifier(mesure("APP-1", "PAT-1", 900, MAINTENANT), HORLOGE).isPresent());
        assertTrue(c.verifier(mesure("APP-1", "PAT-1", -5, MAINTENANT), HORLOGE).isPresent());
        assertTrue(c.verifier(mesure("APP-1", "PAT-1", 0, MAINTENANT), HORLOGE).isEmpty(), "0 bpm = arrêt, à garder");
    }

    /** Vu pendant l'essai de 24 h : la SpO2 d'un patient en agonie, un peu sous 50 %, était jetée. */
    @Test
    void uneSaturationTresBasseEstGardee() {
        for (double v : new double[] {49.8, 35, 1}) assertTrue(c.verifier(saturation(v), HORLOGE).isEmpty(), v + " %");
        for (double v : new double[] {0, 100.5}) assertTrue(c.verifier(saturation(v), HORLOGE).isPresent(), v + " %");
    }

    private static Mesure saturation(double valeur) {
        return new Mesure("APP-1", "PAT-1", "101", TypeParametre.SATURATION_OXYGENE, valeur, MAINTENANT);
    }

    @Test
    void horodatageDuFuturOuTropAncienRefuse() {
        assertTrue(c.verifier(mesure("APP-1", "PAT-1", 72, MAINTENANT.plusSeconds(60)), HORLOGE).isPresent());
        assertTrue(c.verifier(mesure("APP-1", "PAT-1", 72, MAINTENANT.minusSeconds(3600)), HORLOGE).isPresent());
        assertTrue(c.verifier(mesure("APP-1", "PAT-1", 72, MAINTENANT.plusSeconds(2)), HORLOGE).isEmpty(),
                "un petit décalage d'horloge est toléré");
    }

    @Test
    void appareilResteAttacheAuPremierPatient() {
        var attaches = new ControlesMesures.Attaches();
        assertTrue(attaches.coherente(mesure("APP-1", "PAT-1", 72, MAINTENANT)));
        assertTrue(attaches.coherente(mesure("APP-1", "PAT-1", 75, MAINTENANT)));
        assertFalse(attaches.coherente(mesure("APP-1", "PAT-2", 72, MAINTENANT)), "écrire chez un autre patient");
        assertTrue(attaches.coherente(mesure("APP-2", "PAT-2", 72, MAINTENANT)));
    }

    @Test
    void debitLimiteParConnexion() {
        var d = new ControlesMesures.Debit(20);
        int acceptees = 0;
        for (int i = 0; i < 1000; i++) if (d.accepter()) acceptees++;
        assertTrue(acceptees >= 20 && acceptees <= 25, "rafale bornée à ~20, reçu " + acceptees);
        assertTrue(new ControlesMesures.Debit(0).accepter(), "0 = illimité");
    }

    @Test
    void revocation() {
        var r = new ControlesMesures(0, 0, 0, false, Set.of("APP-7"));
        assertTrue(r.estRevoque("APP-7"));
        assertFalse(r.estRevoque("APP-8"));
        assertFalse(r.estRevoque(null));
    }
}
