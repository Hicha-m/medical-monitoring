package com.medmon.traitement;

import com.medmon.modele.Alerte;

import java.util.Optional;

/**
 * Ce qui change après l'évaluation d'une mesure par le {@link MoteurAlertes}.
 * {@code fermee} : alerte qui vient de se terminer (fin renseignée), ou null.
 * {@code ouverte} : alerte qui vient de commencer (id encore null), ou null.
 * Les deux sont renseignées quand le niveau change (ex. HAUTE puis BASSE) :
 * il faut alors traiter la fermeture avant l'ouverture.
 */
public record ResultatEvaluation(Alerte fermee, Alerte ouverte) {
    public static final ResultatEvaluation AUCUN_CHANGEMENT = new ResultatEvaluation(null, null);

    public Optional<Alerte> alerteFermee() { return Optional.ofNullable(fermee); }

    public Optional<Alerte> alerteOuverte() { return Optional.ofNullable(ouverte); }

    public boolean aucunChangement() { return fermee == null && ouverte == null; }
}
