package com.medmon.patients;

/** Pourquoi un séjour se termine. */
public enum MotifSortie {
    RETOUR_DOMICILE("Retour à domicile"),
    TRANSFERT_SERVICE("Transfert dans un service conventionnel"),
    TRANSFERT_SSR("Transfert en soins de suite et réadaptation"),
    /** Le patient quitte les services surveillés : pas de réanimation ici, ou elle est pleine (ADR 0037). */
    TRANSFERT_REANIMATION("Transfert vers une réanimation extérieure"),
    DECES("Décès"),
    SORTIE_CONTRE_AVIS("Sortie contre avis médical"),
    /**
     * Sortie déduite par le poste, jamais envoyée par le SIH : le séjour n'était plus dans le recensement du SIH
     * (panne de liaison, SIH redémarré), ou un soignant a confirmé le départ parce qu'un autre patient attendait le lit (ADR 0030).
     */
    SORTIE_NON_TRANSMISE("Sortie non transmise par le SIH");

    private final String libelle;

    MotifSortie(String libelle) { this.libelle = libelle; }

    public String libelle() { return libelle; }
}
