package com.medmon.persistance;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;

import java.time.Instant;
import java.util.List;

/** Stockage des mesures. Une implémentation par SGBD (PostgreSQL, SQLite...). */
public interface MesureRepository {
    void enregistrer(Mesure mesure);

    /**
     * Enregistre plusieurs mesures en un aller-retour si le SGBD le permet (batch JDBC).
     * Tout ou rien : en cas d'échec, aucune mesure du lot n'est considérée comme enregistrée.
     * Par défaut, une mesure après l'autre.
     */
    default void enregistrerLot(List<Mesure> mesures) {
        for (Mesure m : mesures) enregistrer(m);
    }

    /** Mesures d'un patient pour un type, entre deux instants inclus, triées par horodatage croissant. */
    List<Mesure> historique(String patientId, TypeParametre type, Instant depuis, Instant jusqua);
}
