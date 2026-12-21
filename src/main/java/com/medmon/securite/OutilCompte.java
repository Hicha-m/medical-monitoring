package com.medmon.securite;

import java.io.BufferedReader;
import java.io.Console;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Crée ou modifie un compte.
 * <p>Usage : {@code java -cp ... com.medmon.securite.OutilCompte <identifiant> [fichier] [rôle]}
 * (fichier par défaut : config/comptes.properties ; rôle : infirmier, medecin ou admin, infirmier par défaut pour un
 * nouveau compte et inchangé pour un compte existant). Le mot de passe est demandé sans écho. Le poste en marche prend
 * le changement en compte sans redémarrer.
 */
public final class OutilCompte {
    private OutilCompte() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage : OutilCompte <identifiant> [fichier des comptes] [infirmier|medecin|admin]");
            System.exit(2);
        }
        Path fichier = Path.of(args.length > 1 ? args[1] : "config/comptes.properties");
        Role role = null;
        try {
            if (args.length > 2) role = Role.lire(args[2]);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(2);
        }
        char[] motDePasse;
        Console console = System.console();
        if (console != null) {
            motDePasse = console.readPassword("Mot de passe pour %s : ", args[0]);
            char[] confirmation = console.readPassword("Confirmation : ");
            if (!java.util.Arrays.equals(motDePasse, confirmation)) {
                System.err.println("Les deux saisies diffèrent.");
                System.exit(1);
            }
        } else {
            motDePasse = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine().toCharArray();
        }
        if (motDePasse.length < Authentification.LONGUEUR_MIN) {
            System.err.println("Mot de passe trop court (10 caractères minimum).");
            System.exit(1);
        }
        Authentification.ajouterCompte(fichier, args[0], role, motDePasse);
        System.out.println("Compte « " + args[0] + " » enregistré dans " + fichier);
    }
}
