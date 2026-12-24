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

    /**
     * Note la place actuelle du patient si elle diffère de la dernière connue. Le premier mouvement d'un séjour
     * commence à son admission. Rejouer le même message n'ajoute rien.
     *
     * @return true si un mouvement a été ajouté
     */
    boolean noterMouvement(Sejour sejour, Instant quand);

    /** Parcours du séjour (services, chambres, appareils), dans l'ordre. */
    List<com.medmon.patients.Mouvement> mouvements(String sejourId);

    /** Dernière place de chaque appareil déjà affecté à un patient (liste des moniteurs, ADR 0031). */
    default List<com.medmon.patients.Mouvement> dernieresPlacesDesAppareils() { return List.of(); }

    /** Séjours terminés, les plus récentes sorties d'abord. */
    default List<Sejour> termines(int max) { return List.of(); }
}
