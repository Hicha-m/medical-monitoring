package com.medmon.securite;

/** Ce qu'un compte peut faire. Les routes du serveur vérifient un droit, jamais un rôle directement. */
public enum Droit {
    /** Voir les patients, leurs mesures et leurs alertes. */
    CONSULTER,
    /** Prendre une alerte en compte. */
    ACQUITTER,
    /** Sortir un dossier du poste (export vers un autre logiciel). */
    EXPORTER,
    /** Gérer les comptes et les appareils, lire le journal d'audit. */
    ADMINISTRER
}
