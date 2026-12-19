package com.medmon.config;

/** Valeur de configuration manquante ou hors bornes : le programme refuse de démarrer, avec ce message. */
public class ConfigurationInvalideException extends IllegalStateException {
    public ConfigurationInvalideException(String message) { super(message); }
}
