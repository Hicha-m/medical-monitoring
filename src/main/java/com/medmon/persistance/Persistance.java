package com.medmon.persistance;

import com.medmon.config.Configuration;
import com.medmon.persistance.postgres.PostgresFabrique;

import java.util.Locale;

/**
 * Point d'entrée unique de la persistance : choisit l'implémentation selon la clé {@code db.type}.
 * C'est le seul endroit à modifier pour brancher un autre SGBD (SQLite à l'étape 9).
 */
public final class Persistance {
    private Persistance() {}

    /**
     * Crée la fabrique de repositories décrite par la configuration
     * (clés db.type, db.url, db.utilisateur, db.motdepasse).
     * Le schéma n'est pas créé ici : appeler {@link FabriqueRepositories#initialiserSchema()}.
     *
     * @throws IllegalArgumentException si db.type n'est pas un SGBD pris en charge
     */
    public static FabriqueRepositories creer(Configuration config) {
        String type = config.texte("db.type").toLowerCase(Locale.ROOT);
        return switch (type) {
            case "postgresql" -> new PostgresFabrique(
                    config.texte("db.url"),
                    config.texte("db.utilisateur"),
                    config.texte("db.motdepasse", ""));
            default -> throw new IllegalArgumentException(
                    "db.type non pris en charge : '" + type + "' (valeurs possibles : postgresql)");
        };
    }
}
