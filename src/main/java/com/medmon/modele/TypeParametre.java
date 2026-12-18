package com.medmon.modele;

/**
 * Paramètres vitaux surveillés. Le MVP ne traite que la fréquence cardiaque ;
 * ajouter un paramètre = ajouter une constante ici + ses seuils dans la configuration.
 */
public enum TypeParametre {
    FREQUENCE_CARDIAQUE("Fréquence cardiaque", "bpm");

    private final String libelle;
    private final String unite;

    TypeParametre(String libelle, String unite) {
        this.libelle = libelle;
        this.unite = unite;
    }

    public String libelle() { return libelle; }
    public String unite() { return unite; }
}
