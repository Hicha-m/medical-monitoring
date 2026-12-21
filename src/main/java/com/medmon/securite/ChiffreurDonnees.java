package com.medmon.securite;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Chiffrement au repos des identités (ADR 0021) : AES-256-GCM, inclus dans le JDK. Chaque valeur a son propre nonce
 * aléatoire, et le contexte (« patient|IPP|colonne ») est authentifié : une valeur modifiée, ou recopiée du dossier
 * d'un autre patient, est refusée au déchiffrement. Format : {@code c1:<base64(nonce de 12 octets, texte, étiquette)>}.
 * Thread-safe.
 */
public final class ChiffreurDonnees {
    public static final String PREFIXE = "c1:";
    private static final int OCTETS_CLE = 32, OCTETS_NONCE = 12, BITS_ETIQUETTE = 128;
    private static final SecureRandom HASARD = new SecureRandom();

    /** La valeur n'a pas été chiffrée avec cette clé, ou elle a été modifiée. */
    public static final class DechiffrementImpossibleException extends RuntimeException {
        DechiffrementImpossibleException(String message, Throwable cause) { super(message, cause); }
    }

    private final SecretKeySpec cle;

    public ChiffreurDonnees(byte[] cle) {
        if (cle.length != OCTETS_CLE) throw new IllegalArgumentException("clé de chiffrement : 32 octets attendus (256 bits), reçu " + cle.length);
        this.cle = new SecretKeySpec(cle, "AES");
    }

    /** Clé en base64, ex. {@code openssl rand -base64 32}. */
    public static ChiffreurDonnees depuisBase64(String base64) {
        try {
            return new ChiffreurDonnees(Base64.getDecoder().decode(base64.strip()));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("clé de chiffrement invalide : 32 octets en base64 attendus (openssl rand -base64 32)", e);
        }
    }

    /** Lit la clé du fichier ; au premier lancement, la tire au hasard et crée le fichier (lisible par son seul propriétaire). */
    public static ChiffreurDonnees depuisFichier(Path fichier) {
        try {
            if (!Files.exists(fichier)) {
                Path dossier = fichier.toAbsolutePath().getParent();
                Files.createDirectories(dossier);
                byte[] cle = new byte[OCTETS_CLE];
                HASARD.nextBytes(cle);
                Path neuf = Files.createTempFile(dossier, "cle", ".tmp");   // droits 600
                Files.writeString(neuf, Base64.getEncoder().encodeToString(cle) + "\n");
                Files.move(neuf, fichier);
                System.getLogger(ChiffreurDonnees.class.getName()).log(System.Logger.Level.WARNING,
                        "Clé de chiffrement des identités créée dans " + fichier + " : à sauvegarder, sans elle les "
                                + "identités des patients sont illisibles");
            }
            return depuisBase64(Files.readString(fichier));
        } catch (IOException e) {
            throw new IllegalStateException("clé de chiffrement illisible : " + fichier, e);
        }
    }

    public static boolean estChiffre(String valeur) { return valeur != null && valeur.startsWith(PREFIXE); }

    public String chiffrer(String clair, String contexte) {
        if (clair == null) return null;
        try {
            byte[] nonce = new byte[OCTETS_NONCE];
            HASARD.nextBytes(nonce);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, cle, new GCMParameterSpec(BITS_ETIQUETTE, nonce));
            c.updateAAD(contexte.getBytes(StandardCharsets.UTF_8));
            byte[] texte = clair.getBytes(StandardCharsets.UTF_8);
            byte[] sortie = java.util.Arrays.copyOf(nonce, OCTETS_NONCE + c.getOutputSize(texte.length));
            c.doFinal(texte, 0, texte.length, sortie, OCTETS_NONCE);
            return PREFIXE + Base64.getEncoder().withoutPadding().encodeToString(sortie);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM indisponible", e);
        }
    }

    /** Une valeur sans préfixe (base d'avant le chiffrement) est rendue telle quelle. */
    public String dechiffrer(String valeur, String contexte) {
        if (!estChiffre(valeur)) return valeur;
        try {
            byte[] octets = Base64.getDecoder().decode(valeur.substring(PREFIXE.length()));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, cle, new GCMParameterSpec(BITS_ETIQUETTE, octets, 0, OCTETS_NONCE));
            c.updateAAD(contexte.getBytes(StandardCharsets.UTF_8));
            return new String(c.doFinal(octets, OCTETS_NONCE, octets.length - OCTETS_NONCE), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new DechiffrementImpossibleException("valeur illisible (" + contexte + ") : mauvaise clé ou donnée modifiée", e);
        }
    }
}
