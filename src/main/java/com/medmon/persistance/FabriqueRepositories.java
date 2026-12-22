package com.medmon.persistance;

/**
 * Point unique de création des repositories, choisi par la configuration (clé db.type).
 * Permet de changer de SGBD sans toucher au reste du code.
 */
public interface FabriqueRepositories extends AutoCloseable {
    /** Crée les tables si elles n'existent pas. */
    void initialiserSchema();

    MesureRepository mesures();

    AlerteRepository alertes();

    /** Acquittements et journal d'audit. */
    TraceRepository traces();

    /** Patients et séjours (admissions et sorties transmises par le SIH). */
    SejourRepository sejours();

    /** Certificats d'appareils révoqués. */
    RevocationRepository revocations();

    /** Seuils d'alerte réglés à la main pour un patient. */
    ReglageSeuilRepository reglagesSeuils();

    /** Vrai si la base répond (supervision). */
    default boolean joignable() { return true; }

    @Override
    void close();
}
