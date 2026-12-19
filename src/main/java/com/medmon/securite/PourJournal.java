package com.medmon.securite;

/**
 * Neutralise un texte venu de l'extérieur (appareil, formulaire) avant de l'écrire dans le journal :
 * les caractères de contrôle (retour chariot, saut de ligne, échappements de terminal) deviennent '?',
 * et le texte est tronqué. Empêche de forger de fausses lignes de journal (CWE-117).
 */
public final class PourJournal {
    private static final int LONGUEUR_MAX = 80;

    private PourJournal() {}

    public static String nettoyer(String texte) {
        if (texte == null) return "null";
        StringBuilder sb = new StringBuilder(Math.min(texte.length(), LONGUEUR_MAX + 1));
        for (int i = 0; i < texte.length() && sb.length() < LONGUEUR_MAX; i++) {
            char c = texte.charAt(i);
            sb.append(Character.isISOControl(c) || c == '\u2028' || c == '\u2029' ? '?' : c);
        }
        if (texte.length() > LONGUEUR_MAX) sb.append('…');
        return sb.toString();
    }
}
