package com.medmon.persistance;

/**
 * Erreur d'accès à la base, non vérifiée : les interfaces des repositories ne déclarent pas
 * d'exception, l'appelant décide s'il journalise et continue ou s'il s'arrête.
 */
public class PersistanceException extends RuntimeException {
    public PersistanceException(String message, Throwable cause) { super(message, cause); }

    public PersistanceException(String message) { super(message); }
}
