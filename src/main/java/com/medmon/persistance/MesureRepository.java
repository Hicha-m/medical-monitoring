package com.medmon.persistance;

import com.medmon.modele.AgregatMinute;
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

    // --- Conservation (voir Conservation et docs/adr/0014-conservation.md) -----------------------------------
    // Par défaut rien : le stockage en mémoire est déjà borné en nombre de mesures.

    /** Horodatage de la plus ancienne mesure brute, ou null si aucune. */
    default Instant premiereMesure() { return null; }

    /** Début de la minute la plus récente déjà agrégée, ou null si aucune. */
    default Instant dernierAgregat() { return null; }

    /**
     * Calcule les agrégats par minute (min, max, moyenne, nombre) des mesures brutes de [depuis, jusqua[.
     * Les deux bornes sont des débuts de minute. Une minute déjà agrégée n'est pas recalculée.
     *
     * @return nombre d'agrégats créés
     */
    default int agreger(Instant depuis, Instant jusqua) { return 0; }

    /** Supprime au plus {@code lotMax} mesures brutes antérieures à {@code avant}. Renvoie le nombre supprimé. */
    default int purgerMesures(Instant avant, int lotMax) { return 0; }

    /** Supprime au plus {@code lotMax} agrégats de minutes antérieures à {@code avant}. Renvoie le nombre supprimé. */
    default int purgerAgregats(Instant avant, int lotMax) { return 0; }

    /** Agrégats d'un patient pour un type, de minutes comprises entre deux instants inclus, triés par minute. */
    default List<AgregatMinute> tendance(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        return List.of();
    }
}
