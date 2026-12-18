package com.medmon.securite;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AuthentificationTest {

    /** Horloge réglable pour tester l'expiration et le blocage sans attendre. */
    static final class Horloge extends Clock {
        Instant maintenant = Instant.parse("2026-12-18T20:00:00Z");
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return maintenant; }
    }

    private final Horloge horloge = new Horloge();
    private final Authentification auth = new Authentification(
            Map.of("infirmier", MotsDePasse.hacher("bon-mot-de-passe".toCharArray(), 1000)),
            Duration.ofHours(12), horloge);

    @Test
    void empreinteSaleeEtVerifiable() {
        String e1 = MotsDePasse.hacher("secret".toCharArray());
        String e2 = MotsDePasse.hacher("secret".toCharArray());
        assertNotEquals(e1, e2, "sel aléatoire : deux empreintes différentes");
        assertFalse(e1.contains("secret"));
        assertTrue(MotsDePasse.verifier("secret".toCharArray(), e1));
        assertFalse(MotsDePasse.verifier("Secret".toCharArray(), e1));
        assertFalse(MotsDePasse.verifier("secret".toCharArray(), "n'importe quoi"));
    }

    @Test
    void connexionReussieDonneUneSessionQuiExpire() {
        var r = auth.connecter("infirmier", "bon-mot-de-passe".toCharArray());
        String jeton = assertInstanceOf(Authentification.Resultat.Reussie.class, r).jeton();
        assertTrue(jeton.length() >= 43, "jeton de 256 bits");
        assertEquals("infirmier", auth.session(jeton).orElseThrow());
        horloge.maintenant = horloge.maintenant.plus(Duration.ofHours(12));
        assertTrue(auth.session(jeton).isEmpty(), "session expirée après une garde");
    }

    @Test
    void deconnexionInvalideLaSession() {
        String jeton = ((Authentification.Resultat.Reussie) auth.connecter("infirmier", "bon-mot-de-passe".toCharArray())).jeton();
        auth.deconnecter(jeton);
        assertTrue(auth.session(jeton).isEmpty());
    }

    @Test
    void mauvaisMotDePasseOuCompteInconnuRefuses() {
        assertInstanceOf(Authentification.Resultat.Refusee.class, auth.connecter("infirmier", "faux".toCharArray()));
        assertInstanceOf(Authentification.Resultat.Refusee.class, auth.connecter("inconnu", "faux".toCharArray()));
        assertTrue(auth.session("jeton-invente").isEmpty());
    }

    @Test
    void blocageApresCinqEchecs() {
        for (int i = 0; i < 5; i++) auth.connecter("infirmier", "faux".toCharArray());
        assertInstanceOf(Authentification.Resultat.Bloquee.class,
                auth.connecter("infirmier", "bon-mot-de-passe".toCharArray()), "bloqué même avec le bon mot de passe");
        horloge.maintenant = horloge.maintenant.plus(Duration.ofMinutes(1));
        assertInstanceOf(Authentification.Resultat.Reussie.class, auth.connecter("infirmier", "bon-mot-de-passe".toCharArray()));
    }

    @Test
    void pulverisationDepuisUneAdresseBloqueeQuelQueSoitLIdentifiant() {
        for (int i = 0; i < Authentification.ECHECS_MAX_PAR_ADRESSE; i++) {
            auth.connecter("inconnu-" + i, "faux".toCharArray(), "10.0.0.66");   // 1 essai par identifiant
        }
        assertInstanceOf(Authentification.Resultat.Bloquee.class,
                auth.connecter("infirmier", "bon-mot-de-passe".toCharArray(), "10.0.0.66"));
        assertInstanceOf(Authentification.Resultat.Reussie.class,
                auth.connecter("infirmier", "bon-mot-de-passe".toCharArray(), "10.0.0.7"), "les autres postes passent");
    }

    @Test
    void identifiantsInventesEnMasseNEpuisentPasLaMemoire() {
        for (int i = 0; i < Authentification.ECHECS_SUIVIS_MAX + 500; i++) {
            auth.connecter("x" + i, "faux".toCharArray());
        }
        assertInstanceOf(Authentification.Resultat.Reussie.class,
                auth.connecter("infirmier", "bon-mot-de-passe".toCharArray()));
    }

    @Test
    void fichierDesComptes(@TempDir Path dossier) throws Exception {
        Path f = dossier.resolve("config/comptes.properties");
        String mdp = Authentification.creerCompteSiAbsent(f, "infirmier").orElseThrow();
        assertTrue(Authentification.creerCompteSiAbsent(f, "infirmier").isEmpty(), "pas d'écrasement");
        assertFalse(Files.readString(f).contains(mdp), "jamais de mot de passe en clair dans le fichier");
        Authentification a = Authentification.depuisFichier(f, Duration.ofHours(1));
        assertInstanceOf(Authentification.Resultat.Reussie.class, a.connecter("infirmier", mdp.toCharArray()));
    }
}
