package com.medmon.persistance;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;

import java.time.Instant;
import java.util.List;

/** Stockage des mesures. Une implémentation par SGBD (PostgreSQL, SQLite...). */
public interface MesureRepository {
    void enregistrer(Mesure mesure);

    /** Mesures d'un patient pour un type, entre deux instants inclus, triées par horodatage croissant. */
    List<Mesure> historique(String patientId, TypeParametre type, Instant depuis, Instant jusqua);
}
