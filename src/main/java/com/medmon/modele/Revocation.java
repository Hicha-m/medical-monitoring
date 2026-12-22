package com.medmon.modele;

import java.time.Instant;
import java.util.Objects;

/**
 * Certificat d'appareil refusé par le poste (ADR 0020).
 *
 * @param appareilId nom (CN) du certificat
 * @param serie      numéro de série du certificat en hexadécimal, ou {@link #TOUS} : tous les certificats de l'appareil
 * @param par        administrateur qui a révoqué
 */
public record Revocation(String appareilId, String serie, String motif, String par, Instant le) {
    public static final String TOUS = "*";

    public Revocation {
        if (appareilId == null || !appareilId.matches("[A-Za-z0-9_-]{1,32}")) {
            throw new IllegalArgumentException("identifiant d'appareil invalide");
        }
        if (serie == null || !serie.matches("\\*|[0-9a-f]{1,64}")) {
            throw new IllegalArgumentException("numéro de série invalide");
        }
        Objects.requireNonNull(le, "le");
    }

    public boolean concerne(String appareil, String numeroSerie) {
        return appareilId.equals(appareil) && (serie.equals(TOUS) || serie.equals(numeroSerie));
    }
}
