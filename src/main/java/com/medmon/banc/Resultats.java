package com.medmon.banc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Résultats d'un banc d'essai : affichés au fil de l'eau, puis écrits en CSV dans docs/bancs/. */
final class Resultats {
    private final String nom;
    private final String[] colonnes;
    private final List<String> lignes = new ArrayList<>();

    Resultats(String nom, String... colonnes) {
        this.nom = nom;
        this.colonnes = colonnes;
        System.out.println("| " + String.join(" | ", colonnes) + " |");
        System.out.println("|" + " --- |".repeat(colonnes.length));
    }

    void ajouter(Object... valeurs) {
        if (valeurs.length != colonnes.length) throw new IllegalArgumentException("nombre de colonnes");
        String[] texte = new String[valeurs.length];
        for (int i = 0; i < valeurs.length; i++) {
            Object v = valeurs[i];
            texte[i] = v instanceof Double d ? String.format(Locale.ROOT, d >= 100 ? "%.0f" : "%.2f", d) : String.valueOf(v);
        }
        System.out.println("| " + String.join(" | ", texte) + " |");
        System.out.flush();
        lignes.add(String.join(",", texte));
    }

    void ecrire() throws IOException {
        Path dossier = Path.of("docs/bancs");
        Files.createDirectories(dossier);
        Path fichier = dossier.resolve(nom + ".csv");
        boolean nouveau = !Files.exists(fichier);
        List<String> contenu = new ArrayList<>();
        if (nouveau) contenu.add(String.join(",", colonnes));
        contenu.addAll(lignes);
        Files.write(fichier, contenu, StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        System.out.println("→ " + fichier);
    }
}
