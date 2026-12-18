package com.medmon.diffusion;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;

/** Pousse les événements vers le tableau de bord (implémentation SSE dans le module web). */
public interface DiffuseurEvenements {
    void publierMesure(Mesure mesure);

    /** Appelé à l'ouverture et à la fermeture d'une alerte. */
    void publierAlerte(Alerte alerte);
}
