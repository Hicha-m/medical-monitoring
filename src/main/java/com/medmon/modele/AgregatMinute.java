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

    /**
     * Regroupe des résumés d'un même patient et paramètre (triés) par pas plus large : une courbe de 7 jours n'a pas
     * besoin de 10 000 points. Le minimum et le maximum restent exacts, la moyenne est pondérée par le nombre de mesures.
     */
    public static java.util.List<AgregatMinute> regrouper(java.util.List<AgregatMinute> liste, java.time.Duration pas) {
        long s = pas.toSeconds();
        if (s <= 60) return liste;
        java.util.List<AgregatMinute> r = new java.util.ArrayList<>();
        for (AgregatMinute a : liste) {
            Instant debut = Instant.ofEpochSecond(Math.floorDiv(a.minute.getEpochSecond(), s) * s);
            AgregatMinute d = r.isEmpty() ? null : r.getLast();
            if (d == null || !d.minute.equals(debut)) {
                r.add(new AgregatMinute(a.patientId, a.type, debut, a.minimum, a.maximum, a.moyenne, a.nombre));
                continue;
            }
            int n = d.nombre + a.nombre;
            r.set(r.size() - 1, new AgregatMinute(a.patientId, a.type, debut, Math.min(d.minimum, a.minimum),
                    Math.max(d.maximum, a.maximum), (d.moyenne * d.nombre + a.moyenne * a.nombre) / n, n));
        }
        return r;
    }
}
