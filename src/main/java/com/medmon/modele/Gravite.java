package com.medmon.modele;

/**
 * Gravité d'une alerte, indépendante de sa direction ({@link NiveauAlerte}).
 * Une FC à 105 et une FC à 180 sont toutes deux HAUTES, mais seule la seconde est CRITIQUE :
 * le tableau de bord les distingue pour que les vraies urgences ne se perdent pas dans les autres.
 */
public enum Gravite {
    /** Hors de la plage normale, à surveiller. */
    AVERTISSEMENT,
    /** Au-delà du seuil critique : intervention rapide. */
    CRITIQUE;

    public Gravite max(Gravite autre) {
        return autre != null && autre.ordinal() > ordinal() ? autre : this;
    }
}
