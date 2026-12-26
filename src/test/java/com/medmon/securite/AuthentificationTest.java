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

    /** Un écran de surveillance ne s'éteint pas seul à la fin de la garde, mais il ne peut plus agir (ADR 0039). */
    @Test
    void unEcranOuvertGardeLAffichageSeulApresLaFinDeLaSession() {
        String jeton = ((Authentification.Resultat.Reussie) auth.connecter("infirmier", "bon-mot-de-passe".toCharArray())).jeton();
        horloge.maintenant = horloge.maintenant.plus(Duration.ofHours(12)).minusSeconds(1);
        auth.ecranOuvert(jeton);
        assertTrue(auth.compte(jeton).orElseThrow().peut(Droit.ACQUITTER), "session en cours : tous les droits du rôle");

        horloge.maintenant = horloge.maintenant.plusSeconds(1);
        for (int heure = 0; heure < 100; heure++) {
            auth.ecranOuvert(jeton);
            horloge.maintenant = horloge.maintenant.plus(Duration.ofMinutes(29));
            var c = auth.compte(jeton).orElseThrow();
            assertTrue(c.ecranSeul());
            assertEquals(java.util.Set.of(Droit.CONSULTER), c.droits());
        }
        horloge.maintenant = horloge.maintenant.plus(Duration.ofMinutes(1));
        assertTrue(auth.compte(jeton).isEmpty(), "écran fermé depuis 30 minutes");
        auth.ecranOuvert(jeton);
        assertTrue(auth.session(jeton).isEmpty(), "une session fermée ne revient pas");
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

    private static String jeton(Authentification a, String id, String mdp) {
        return assertInstanceOf(Authentification.Resultat.Reussie.class, a.connecter(id, mdp.toCharArray())).jeton();
    }

    @Test
    void unFichierDAvantLesRolesDonneDesInfirmiers(@org.junit.jupiter.api.io.TempDir java.nio.file.Path d) throws Exception {
        java.nio.file.Path f = d.resolve("comptes.properties");
        java.nio.file.Files.writeString(f, "ancien=" + MotsDePasse.hacher("ancien-mot".toCharArray(), 1000) + "\n");
        Authentification a = Authentification.depuisFichier(f, Duration.ofHours(1));
        assertEquals(Role.INFIRMIER, a.compte(jeton(a, "ancien", "ancien-mot")).orElseThrow().role());
        // Aucun administrateur : le poste en crée un au démarrage, sans toucher aux comptes existants.
        assertTrue(Authentification.garantirRole(f, "ancien", Role.ADMIN).orElseThrow().getKey().equals("ancien-2"), "nom déjà pris");
        assertTrue(Authentification.garantirRole(f, "admin", Role.ADMIN).isEmpty(), "un seul suffit");
        assertEquals(2, Authentification.depuisFichier(f, Duration.ofHours(1)).comptes().size());
    }

    @Test
    void changementsDeCompteSansRedemarrage(@org.junit.jupiter.api.io.TempDir java.nio.file.Path d) {
        java.nio.file.Path f = d.resolve("comptes.properties");
        Authentification.ajouterCompte(f, "chef", Role.ADMIN, "mot-de-passe-chef".toCharArray());
        Authentification.ajouterCompte(f, "nawfal", "mot-de-passe-1".toCharArray());
        Authentification a = Authentification.depuisFichier(f, Duration.ofHours(1));
        String s = jeton(a, "nawfal", "mot-de-passe-1");

        a.enregistrerCompte("nawfal", Role.MEDECIN, null);
        assertEquals(Role.MEDECIN, a.compte(s).orElseThrow().role(), "nouveau rôle sur la session ouverte");

        // Mot de passe changé par la commande OutilCompte (autre processus) : le rôle reste, la session tombe.
        Authentification.ajouterCompte(f, "nawfal", "mot-de-passe-2".toCharArray());
        a.rechargerSiModifie();
        assertTrue(a.compte(s).isEmpty());
        String s2 = jeton(a, "nawfal", "mot-de-passe-2");
        assertEquals(Role.MEDECIN, a.compte(s2).orElseThrow().role());

        a.supprimerCompte("nawfal");
        assertTrue(a.compte(s2).isEmpty(), "compte supprimé : session fermée");
        assertInstanceOf(Authentification.Resultat.Refusee.class, a.connecter("nawfal", "mot-de-passe-2".toCharArray()));

        assertThrows(IllegalArgumentException.class, () -> a.supprimerCompte("chef"), "dernier administrateur");
        assertThrows(IllegalArgumentException.class, () -> a.enregistrerCompte("chef", Role.INFIRMIER, null));
        assertThrows(IllegalArgumentException.class, () -> a.enregistrerCompte("a;b", Role.INFIRMIER, "assez-long-1".toCharArray()));
        assertThrows(IllegalArgumentException.class, () -> a.enregistrerCompte("omar", Role.INFIRMIER, "court".toCharArray()));
    }

    @Test
    void unFichierDeComptesAbimeNEnfermePersonneDehors(@org.junit.jupiter.api.io.TempDir java.nio.file.Path d) throws Exception {
        java.nio.file.Path f = d.resolve("comptes.properties");
        Authentification.ajouterCompte(f, "omar", "mot-de-passe-1".toCharArray());
        Authentification a = Authentification.depuisFichier(f, Duration.ofHours(1));
        java.nio.file.Files.writeString(f, "omar=PATRON;xxx\n");
        a.rechargerSiModifie();
        jeton(a, "omar", "mot-de-passe-1");
    }
}
