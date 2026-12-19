package com.medmon.modele;

/**
 * Plage normale d'un paramètre : en dehors de [min, max], une alerte est levée.
 * Seuils critiques optionnels : en dessous de {@code critiqueMin} ou au-dessus de {@code critiqueMax},
 * l'alerte est {@link Gravite#CRITIQUE}. {@code Double.NaN} = pas de seuil critique de ce côté.
 */
public record Seuil(TypeParametre type, double min, double max, double critiqueMin, double critiqueMax) {
    public Seuil {
        if (min > max) throw new IllegalArgumentException("min > max pour " + type);
        if (!Double.isNaN(critiqueMin) && critiqueMin > min) {
            throw new IllegalArgumentException("critiqueMin doit être <= min pour " + type);
        }
        if (!Double.isNaN(critiqueMax) && critiqueMax < max) {
            throw new IllegalArgumentException("critiqueMax doit être >= max pour " + type);
        }
    }

    /** Seuil sans niveau critique : toute alerte est un avertissement. */
    public Seuil(TypeParametre type, double min, double max) {
        this(type, min, max, Double.NaN, Double.NaN);
    }

    public boolean estHorsPlage(double valeur) {
        return valeur < min || valeur > max;
    }

    /** Gravité d'une valeur hors plage (sans objet si la valeur est dans la plage). */
    public Gravite gravite(double valeur) {
        boolean critique = (!Double.isNaN(critiqueMin) && valeur < critiqueMin)
                || (!Double.isNaN(critiqueMax) && valeur > critiqueMax);
        return critique ? Gravite.CRITIQUE : Gravite.AVERTISSEMENT;
    }
}
