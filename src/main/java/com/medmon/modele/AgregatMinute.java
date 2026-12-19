package com.medmon.modele;

import java.time.Instant;
import java.util.Objects;

/**
 * Résumé d'une minute de mesures pour un patient et un paramètre : ce qui reste des mesures brutes une fois
 * purgées (voir {@code persistance.Conservation}). Le minimum et le maximum sont gardés exprès : une moyenne
 * seule effacerait une chute de SpO2 de quelques secondes.
 *
 * Le même enregistrement sert pour le résumé par heure (niveau suivant, quand le budget de stockage est atteint).
 *
 * @param minute début de la période résumée (minute, ou heure pour un résumé horaire)
 */
public record AgregatMinute(String patientId, TypeParametre type, Instant minute,
                            double minimum, double maximum, double moyenne, int nombre) {
    public AgregatMinute {
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(minute, "minute");
        if (nombre < 1) throw new IllegalArgumentException("nombre doit être ≥ 1");
    }
}
