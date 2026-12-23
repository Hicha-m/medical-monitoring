package com.medmon.persistance;

import com.medmon.modele.Alerte;

import java.util.List;

public interface AlerteRepository {
    /** Enregistre une nouvelle alerte et la renvoie avec son id. */
    Alerte ouvrir(Alerte alerte);

    /** Enregistre la fin d'une alerte déjà ouverte (id non null, fin non null). */
    void fermer(Alerte alerte);

    List<Alerte> actives();

    /** Le patient a changé de lit : ses alertes actives prennent la nouvelle chambre (l'ancienne est dans ses mouvements). */
    default void deplacer(String patientId, String chambre) { }

    /**
     * Alertes ouvertes depuis l'instant donné, plus celles encore actives, les plus récentes d'abord.
     * Sert au journal des alertes du tableau de bord.
     */
    default List<Alerte> recentes(java.time.Instant depuis) {
        return actives();
    }

    /** Alertes d'un patient commencées entre deux instants (bilan d'un séjour), dans l'ordre. */
    default List<Alerte> duPatient(String patientId, java.time.Instant depuis, java.time.Instant jusqua) {
        return List.of();
    }

    /** Une alerte par son numéro. */
    default java.util.Optional<Alerte> parId(long id) { return java.util.Optional.empty(); }
}
