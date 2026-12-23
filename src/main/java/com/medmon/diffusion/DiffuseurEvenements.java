package com.medmon.diffusion;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;

/** Pousse les événements vers le tableau de bord (implémentation SSE dans le module web). */
public interface DiffuseurEvenements {
    void publierMesure(Mesure mesure);

    /** Appelé à l'ouverture et à la fermeture d'une alerte. */
    void publierAlerte(Alerte alerte);

    /** Le patient a changé de lit : les données gardées pour les écrans le suivent. */
    default void deplacerPatient(String patientId, String chambre, String appareilId) { }
}
