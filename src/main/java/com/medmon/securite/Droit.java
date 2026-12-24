package com.medmon.securite;

/** Ce qu'un compte peut faire. Les routes du serveur vérifient un droit, jamais un rôle directement. */
public enum Droit {
    /** Voir les patients, leurs mesures et leurs alertes. */
    CONSULTER,
    /** Prendre une alerte en compte. */
    ACQUITTER,
    /** Confirmer le départ d'un patient dont la sortie s'est perdue, quand un autre attend son lit (ADR 0030). */
    LIBERER_LIT,
    /** Changer les seuils d'alerte d'un patient (ADR 0025). */
    REGLER_SEUILS,
    /** Sortir un dossier du poste (export vers un autre logiciel). */
    EXPORTER,
    /** Gérer les comptes et les appareils, lire le journal d'audit. */
    ADMINISTRER
}
