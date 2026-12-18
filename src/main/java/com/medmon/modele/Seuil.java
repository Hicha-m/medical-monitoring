package com.medmon.modele;

/** Plage normale d'un paramètre : en dehors de [min, max], une alerte est levée. */
public record Seuil(TypeParametre type, double min, double max) {
    public Seuil {
        if (min > max) throw new IllegalArgumentException("min > max pour " + type);
    }

    public boolean estHorsPlage(double valeur) {
        return valeur < min || valeur > max;
    }
}
