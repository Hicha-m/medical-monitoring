package com.medmon.modele;

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;

/**
 * Seuils d'un paramètre réglés à la main pour un séjour (ADR 0025). Ils remplacent ceux de la pathologie jusqu'à la
 * sortie du patient ou jusqu'au retour aux seuils d'origine. Avec {@link #SERVICE} à la place du séjour, le réglage
 * vaut pour tout le service et remplace la valeur de la configuration (ADR 0027).
 *
 * @param par soignant qui a fait le réglage
 */
public record ReglageSeuil(String sejourId, Seuil seuil, String par, Instant le) {
    /** « Séjour » des seuils du service. Un identifiant envoyé par le SIH ne peut pas contenir ce caractère. */
    public static final String SERVICE = "*";

    public ReglageSeuil {
        if (sejourId == null || sejourId.isBlank()) throw new IllegalArgumentException("séjour manquant");
        Objects.requireNonNull(seuil, "seuil");
        Objects.requireNonNull(par, "par");
        Objects.requireNonNull(le, "le");
    }

    public TypeParametre type() { return seuil.type(); }

    /**
     * Contrôle un réglage saisi par un soignant. {@link Seuil} garantit déjà l'ordre des bornes ; ici, les bornes
     * doivent rester dans ce que le capteur sait mesurer, et une limite critique qui existe à l'origine peut être
     * déplacée mais pas supprimée : un réglage ne doit pas pouvoir rendre muette une urgence.
     *
     * @param origine seuils que ce réglage remplace (pathologie ou configuration)
     * @throws IllegalArgumentException avec un message à montrer au soignant
     */
    public static void verifier(Seuil s, Seuil origine) {
        TypeParametre t = s.type();
        for (double v : new double[]{s.min(), s.max(), s.critiqueMin(), s.critiqueMax()}) {
            if (!Double.isNaN(v) && (v < t.plausibleMin() || v > t.plausibleMax())) {
                throw new IllegalArgumentException(String.format(Locale.FRENCH, "chaque limite doit être entre %s et %s %s",
                        court(t.plausibleMin()), court(t.plausibleMax()), t.unite()));
            }
        }
        if (Double.isNaN(s.min()) || Double.isNaN(s.max()) || s.min() >= s.max()) {
            throw new IllegalArgumentException("la limite basse doit être en dessous de la limite haute");
        }
        if (Double.isNaN(s.critiqueMin()) && !Double.isNaN(origine.critiqueMin())
                || Double.isNaN(s.critiqueMax()) && !Double.isNaN(origine.critiqueMax())) {
            throw new IllegalArgumentException("une limite critique peut être déplacée, pas supprimée");
        }
    }

    /** Pour le journal d'audit : « Fréquence cardiaque 50 à 110 bpm, critique sous 40 et au-dessus de 150 ». */
    public static String resume(Seuil s) {
        StringBuilder sb = new StringBuilder(s.type().libelle()).append(' ').append(court(s.min())).append(" à ")
                .append(court(s.max())).append(' ').append(s.type().unite());
        boolean bas = !Double.isNaN(s.critiqueMin()), haut = !Double.isNaN(s.critiqueMax());
        if (bas || haut) sb.append(", critique");
        if (bas) sb.append(" sous ").append(court(s.critiqueMin()));
        if (bas && haut) sb.append(" et");
        if (haut) sb.append(" au-dessus de ").append(court(s.critiqueMax()));
        return sb.toString();
    }

    private static String court(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.format(Locale.FRENCH, "%.1f", v);
    }
}
