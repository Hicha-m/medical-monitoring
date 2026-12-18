package com.medmon.modele;

/**
 * Paramètres vitaux surveillés. Le MVP ne traite que la fréquence cardiaque ;
 * ajouter un paramètre = ajouter une constante ici + ses seuils dans la configuration.
 */
public enum TypeParametre {
    /** Plage physiologiquement possible : 0 (arrêt) à 350 bpm (au-delà : artefact de capteur). */
    FREQUENCE_CARDIAQUE("Fréquence cardiaque", "bpm", 0, 350);

    private final String libelle;
    private final String unite;
    private final double plausibleMin;
    private final double plausibleMax;

    TypeParametre(String libelle, String unite, double plausibleMin, double plausibleMax) {
        this.libelle = libelle;
        this.unite = unite;
        this.plausibleMin = plausibleMin;
        this.plausibleMax = plausibleMax;
    }

    /** Valeur la plus basse qu'un capteur en état de marche peut renvoyer ; en dessous, la mesure est refusée. */
    public double plausibleMin() { return plausibleMin; }
    /** Valeur la plus haute qu'un capteur en état de marche peut renvoyer ; au-dessus, la mesure est refusée. */
    public double plausibleMax() { return plausibleMax; }

    public String libelle() { return libelle; }
    public String unite() { return unite; }
}
