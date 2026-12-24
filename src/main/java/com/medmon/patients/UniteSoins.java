package com.medmon.patients;

/**
 * Services surveillés par le poste (ADR 0037). Le code voyage dans les messages du SIH ({@code unite=REA}) et en base.
 * Le poste n'exige pas de connaître le code : un service inconnu est surveillé pareil, et affiché avec son code.
 */
public enum UniteSoins {
    /** Réanimation adulte polyvalente : service de référence du projet. */
    REA("Réanimation"),
    /** Unité de surveillance continue, dite aussi de soins continus. */
    USC("USC");

    private final String libelle;

    UniteSoins(String libelle) { this.libelle = libelle; }

    public String libelle() { return libelle; }
}
