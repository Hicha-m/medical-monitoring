package com.medmon.simulateur;

import com.medmon.modele.TypeParametre;

/**
 * Produit la suite des valeurs d'un paramètre vital pour un patient simulé.
 * Une instance par appareil : l'implémentation garde son état d'une mesure à l'autre.
 */
public interface GenerateurParametre {

    /** Paramètre produit par ce générateur. */
    TypeParametre type();

    /** Calcule et renvoie la valeur de la mesure suivante. */
    double suivante();

    /** État courant (normal ou épisode anormal), utilisé pour journaliser les changements. */
    EtatPatient etat();

    /** Change la probabilité d'épisode anormal aléatoire (panneau de régie) ; sans effet si non gérée. */
    default void definirProbabiliteAnomalie(double probabilite) {}

    /** Déclenche tout de suite un épisode aléatoire du générateur ; sans effet si non géré. */
    default void declencherEpisode(EtatPatient type) {}
}
