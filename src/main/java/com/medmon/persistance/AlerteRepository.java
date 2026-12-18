package com.medmon.persistance;

import com.medmon.modele.Alerte;

import java.util.List;

public interface AlerteRepository {
    /** Enregistre une nouvelle alerte et la renvoie avec son id. */
    Alerte ouvrir(Alerte alerte);

    /** Enregistre la fin d'une alerte déjà ouverte (id non null, fin non null). */
    void fermer(Alerte alerte);

    List<Alerte> actives();
}
