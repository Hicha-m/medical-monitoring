package com.medmon.persistance;

import com.medmon.patients.MotifSortie;
import com.medmon.patients.Sejour;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Patients et séjours transmis par le SIH (ADR 0017). */
public interface SejourRepository {
    /**
     * Enregistre une admission, ou met à jour un séjour en cours (même numéro : chambre, appareil...). L'identité du
     * patient est créée ou mise à jour (même IPP). Un séjour déjà clos n'est jamais rouvert.
     *
     * @return false si le séjour existe et est clos (message en retard ou rejoué)
     */
    boolean enregistrer(Sejour sejour);

    /** Clôt un séjour en cours. @return false s'il était inconnu ou déjà clos. */
    boolean cloturer(String sejourId, Instant sortie, MotifSortie motif);

    /** Séjours sans date de sortie, triés par chambre. */
    List<Sejour> enCours();

    Optional<Sejour> parId(String sejourId);

    /** Séjours terminés, les plus récentes sorties d'abord. */
    default List<Sejour> termines(int max) { return List.of(); }
}
