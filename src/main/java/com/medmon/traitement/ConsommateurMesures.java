package com.medmon.traitement;

import com.medmon.modele.Mesure;

/**
 * Ce que le serveur de réception appelle pour chaque mesure valide reçue.
 * Doit être thread-safe : plusieurs appareils envoient en parallèle.
 */
@FunctionalInterface
public interface ConsommateurMesures {
    void consommer(Mesure mesure);
}
