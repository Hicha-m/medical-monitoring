package com.medmon.simulateur;

/** État simulé d'un patient pour un paramètre : normal, ou en épisode anormal (haut ou bas). */
public enum EtatPatient {
    NORMAL("normal"),
    /** Valeur anormalement haute (tachycardie pour la fréquence cardiaque). */
    EPISODE_HAUT("tachycardie"),
    /** Valeur anormalement basse (bradycardie pour la fréquence cardiaque). */
    EPISODE_BAS("bradycardie");

    private final String libelle;

    EtatPatient(String libelle) { this.libelle = libelle; }

    public String libelle() { return libelle; }
}
