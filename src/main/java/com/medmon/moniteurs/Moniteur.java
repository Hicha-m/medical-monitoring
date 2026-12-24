package com.medmon.moniteurs;

import java.time.Instant;

/**
 * Un moniteur et son état à un instant donné.
 *
 * @param detail         ce qui ne va pas, en clair ; null si tout va bien
 * @param patientId      IPP du patient, null si le moniteur est libre
 * @param patient        nom affiché, null si le patient n'est pas identifié
 * @param relie          relié au poste en ce moment
 * @param relieDepuis    relié, ou coupé, depuis ; null s'il ne s'est jamais relié depuis le démarrage du poste
 * @param derniereMesure dernière mesure acceptée depuis le démarrage du poste, ou null
 * @param perdues        mesures de ce patient perdues en route (ADR 0032) ; null si le moniteur est libre ou ne numérote pas
 */
public record Moniteur(String appareilId, EtatMoniteur etat, String detail, String unite, String chambre, String lit,
                       String patientId, String patient, boolean relie, Instant relieDepuis, Instant derniereMesure, Long perdues) {}
