package com.medmon.securite;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Hachage des mots de passe des soignants avec PBKDF2-HMAC-SHA256 (inclus dans le JDK, sans dépendance).
 * Format stocké : {@code pbkdf2-sha256$<itérations>$<sel base64>$<empreinte base64>}.
 * Le sel aléatoire empêche les tables précalculées ; les 210 000 itérations (recommandation OWASP 2023)
 * rendent une attaque par force brute très lente. Le mot de passe en clair n'est jamais stocké.
 */
public final class MotsDePasse {
    static final String PREFIXE = "pbkdf2-sha256";
    static final int ITERATIONS = 210_000;
    private static final int OCTETS_SEL = 16;
    private static final int BITS_EMPREINTE = 256;
    private static final SecureRandom HASARD = new SecureRandom();

    private MotsDePasse() {}

    public static String hacher(char[] motDePasse) {
        return hacher(motDePasse, ITERATIONS);
    }

    static String hacher(char[] motDePasse, int iterations) {
        byte[] sel = new byte[OCTETS_SEL];
        HASARD.nextBytes(sel);
        byte[] empreinte = pbkdf2(motDePasse, sel, iterations);
        Base64.Encoder b64 = Base64.getEncoder().withoutPadding();
        return PREFIXE + "$" + iterations + "$" + b64.encodeToString(sel) + "$" + b64.encodeToString(empreinte);
    }

    /** Vrai si le mot de passe correspond à l'empreinte stockée (comparaison en temps constant). */
    public static boolean verifier(char[] motDePasse, String stocke) {
        if (stocke == null) return false;
        String[] p = stocke.split("\\$");
        if (p.length != 4 || !PREFIXE.equals(p[0])) return false;
        try {
            int iterations = Integer.parseInt(p[1]);
            byte[] sel = Base64.getDecoder().decode(p[2]);
            byte[] attendue = Base64.getDecoder().decode(p[3]);
            return MessageDigest.isEqual(attendue, pbkdf2(motDePasse, sel, iterations));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static byte[] pbkdf2(char[] motDePasse, byte[] sel, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(motDePasse, sel, iterations, BITS_EMPREINTE);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2 indisponible", e);
        } finally {
            spec.clearPassword();
        }
    }

    /** Mot de passe aléatoire lisible (pour le compte créé en mode développement). */
    public static String aleatoire(int longueur) {
        String alphabet = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < longueur; i++) sb.append(alphabet.charAt(HASARD.nextInt(alphabet.length())));
        return sb.toString();
    }
}
