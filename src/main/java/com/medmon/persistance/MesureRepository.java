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

    // --- Conservation (voir Conservation, ADR 0014 et ADR 0016) ---------------------------------------------
    // Par défaut rien : le stockage en mémoire est déjà borné en nombre de mesures.

    /** Horodatage de la plus ancienne mesure brute, ou null si aucune. */
    default Instant premiereMesure() { return null; }

    /** Début de la minute la plus récente déjà agrégée, ou null si aucune. */
    default Instant dernierAgregat() { return null; }

    /** Début de l'heure la plus récente déjà agrégée, ou null si aucune. */
    default Instant dernierAgregatHeure() { return null; }

    /** Début de la période la plus ancienne encore présente à ce niveau, ou null si la table est vide. */
    default Instant plusAncien(NiveauDetail niveau) { return niveau == NiveauDetail.BRUTES ? premiereMesure() : null; }

    /**
     * Calcule les agrégats par minute (min, max, moyenne, nombre) des mesures brutes de [depuis, jusqua[.
     * Les deux bornes sont des débuts de minute. Une minute déjà agrégée n'est pas recalculée.
     *
     * @return nombre d'agrégats créés
     */
    default int agreger(Instant depuis, Instant jusqua) { return 0; }

    /**
     * Calcule les agrégats par heure à partir des agrégats par minute de [depuis, jusqua[ (débuts d'heure).
     * La moyenne horaire est pondérée par le nombre de mesures de chaque minute.
     */
    default int agregerHeures(Instant depuis, Instant jusqua) { return 0; }

    /** Supprime au plus {@code lotMax} mesures brutes antérieures à {@code avant}. Renvoie le nombre supprimé. */
    default int purgerMesures(Instant avant, int lotMax) { return 0; }

    /** Supprime au plus {@code lotMax} agrégats de minutes antérieures à {@code avant}. Renvoie le nombre supprimé. */
    default int purgerAgregats(Instant avant, int lotMax) { return 0; }

    /** Supprime au plus {@code lotMax} agrégats d'heures antérieures à {@code avant}. Renvoie le nombre supprimé. */
    default int purgerAgregatsHeure(Instant avant, int lotMax) { return 0; }

    /**
     * Nombre de lignes à ce niveau. Peut être une estimation tenue à jour par le SGBD (PostgreSQL :
     * statistiques de la table) : il sert à piloter le budget de stockage, pas à compter des mesures.
     */
    default long lignes(NiveauDetail niveau) { return 0; }

    /** Place occupée par une ligne de ce niveau, index compris (mesurée : docs/decisions.md, D-23). */
    default long octetsParLigne(NiveauDetail niveau) { return 0; }

    /** Taille réelle des tables de mesures sur le disque, index compris, ou -1 si inconnue. */
    default long octetsSurDisque() { return -1; }

    /** Agrégats d'un patient pour un type, de minutes comprises entre deux instants inclus, triés par minute. */
    default List<AgregatMinute> tendance(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        return List.of();
    }

    /** Agrégats horaires d'un patient pour un type, entre deux instants inclus, triés par heure. */
    default List<AgregatMinute> tendanceHoraire(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        return List.of();
    }

    // --- Long terme (ADR 0018) --------------------------------------------------------------------------------

    /**
     * Supprime au plus {@code lotMax} blocs de mesures de [depuis, avant[ dont le patient n'est plus là : séjour
     * terminé avant {@code partiAvant}, ou jamais admis. Les patients présents gardent tout leur détail.
     */
    default int purgerPartis(Instant depuis, Instant avant, Instant partiAvant, int lotMax) { return 0; }

    /**
     * Copie, pour les alertes commencées avant {@code alertesAvant} et pas encore traitées (50 au plus), les blocs de
     * mesures de tous les paramètres du patient de {@code autour} avant à {@code autour} après leur début.
     *
     * @return nombre d'alertes traitées
     */
    default int capturerContextes(Instant alertesAvant, java.time.Duration autour) { return 0; }

    /** Mesures gardées autour d'une alerte (tous paramètres), triées ; vide si non capturées. */
    default List<Mesure> contexte(long alerteId) { return List.of(); }

    /** Séjours terminés avant {@code sortisAvant} qui n'ont pas encore de bilan. */
    default List<String> sejoursSansBilan(Instant sortisAvant, int max) { return List.of(); }

    /** Enregistre le bilan d'un séjour (liste vide : séjour sans mesure). Rejouer ne change rien. */
    default void enregistrerBilan(String sejourId, List<com.medmon.modele.BilanParametre> bilan) { }

    /** Bilan d'un séjour terminé, ou vide s'il n'est pas (encore) calculé. */
    default List<com.medmon.modele.BilanParametre> bilan(String sejourId) { return List.of(); }
}
