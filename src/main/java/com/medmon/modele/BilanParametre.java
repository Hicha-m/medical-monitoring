package com.medmon.modele;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Bilan d'un paramètre sur tout un séjour (ADR 0018) : résumé global et une courbe d'environ 200 points dont le
 * pas s'adapte à la durée du séjour (7 min pour un jour, 1 h pour une semaine, 4 h pour un mois).
 *
 * @param debut  début du premier point
 * @param pasSecondes durée couverte par chaque point
 * @param points un point par pas (null : aucune mesure pendant ce pas, par exemple capteur débranché)
 */
public record BilanParametre(TypeParametre type, Instant debut, int pasSecondes, double minimum, double maximum,
                             double moyenne, long nombre, List<Point> points) {
    /** Min, max et moyenne d'un pas. */
    public record Point(double minimum, double maximum, double moyenne) {}

    public BilanParametre {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(debut, "debut");
        if (pasSecondes <= 0) throw new IllegalArgumentException("pas ≤ 0");
        points = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(points));
    }
}
