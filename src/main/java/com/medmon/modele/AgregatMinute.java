package com.medmon.modele;

import java.time.Instant;
import java.util.Objects;

/**
 * Résumé d'une minute de mesures pour un patient et un paramètre : ce qui reste des mesures brutes une fois
 * purgées (voir {@code persistance.Conservation}). Le minimum et le maximum sont gardés exprès : une moyenne
 * seule effacerait une chute de SpO2 de quelques secondes.
 *
 * @param minute début de la minute (secondes et fractions à zéro)
 */
public record AgregatMinute(String patientId, String chambre, TypeParametre type, Instant minute,
                            double minimum, double maximum, double moyenne, int nombre) {
    public AgregatMinute {
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(chambre, "chambre");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(minute, "minute");
        if (nombre < 1) throw new IllegalArgumentException("nombre doit être ≥ 1");
    }
}
