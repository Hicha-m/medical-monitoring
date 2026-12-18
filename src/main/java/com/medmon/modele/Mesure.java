package com.medmon.modele;

import java.time.Instant;
import java.util.Objects;

/** Une valeur relevée par un appareil pour un patient, à un instant donné. */
public record Mesure(String appareilId, String patientId, String chambre,
                     TypeParametre type, double valeur, Instant horodatage) {
    public Mesure {
        Objects.requireNonNull(appareilId, "appareilId");
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(chambre, "chambre");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(horodatage, "horodatage");
    }
}
