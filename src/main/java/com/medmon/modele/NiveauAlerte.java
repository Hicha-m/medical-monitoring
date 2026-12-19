package com.medmon.modele;

/**
 * Nature d'une alerte : valeur trop basse, trop haute, ou alerte technique (l'appareil n'envoie plus rien).
 */
public enum NiveauAlerte {
    BASSE,
    HAUTE,
    /** Alerte technique : aucune mesure reçue pour ce patient et ce paramètre depuis le délai configuré. */
    SIGNAL_PERDU;

    public boolean estTechnique() { return this == SIGNAL_PERDU; }
}
