package com.medmon.modele;

import java.time.Instant;
import java.util.Objects;

/**
 * Un morceau de courbe envoyé par un moniteur : des échantillons d'un octet, à pas constant.
 *
 * @param debut instant du premier échantillon, à l'heure du moniteur
 * @param pasMs durée entre deux échantillons (8 ms = 125 Hz)
 */
public record Onde(String appareilId, String patientId, String chambre, TypeOnde type, Instant debut, int pasMs,
                   byte[] echantillons) {
    public Onde {
        Objects.requireNonNull(appareilId, "appareilId");
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(chambre, "chambre");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(debut, "debut");
        Objects.requireNonNull(echantillons, "echantillons");
    }
}
