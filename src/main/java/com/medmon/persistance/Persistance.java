package com.medmon.persistance;

import com.medmon.config.Configuration;
import com.medmon.persistance.memoire.MemoireFabrique;
import com.medmon.persistance.postgres.PostgresFabrique;
import com.medmon.persistance.sqlite.SqliteFabrique;

import java.util.Locale;

/**
 * Point d'entrée unique de la persistance : choisit l'implémentation selon la clé {@code db.type}.
 * C'est le seul endroit à modifier pour brancher un autre SGBD.
 */
public final class Persistance {
    private Persistance() {}

    /**
     * Crée la fabrique de repositories décrite par la configuration
     * (db.type, db.url, db.utilisateur, db.motdepasse, db.pool.taille, db.pool.attenteMaxMs).
     * Le schéma n'est pas créé ici : appeler {@link FabriqueRepositories#initialiserSchema()}.
     *
     * @throws IllegalArgumentException si db.type n'est pas un SGBD pris en charge
     */
    public static FabriqueRepositories creer(Configuration config) {
        String type = config.texte("db.type").toLowerCase(Locale.ROOT);
        int taillePool = config.entier("db.pool.taille", PostgresFabrique.TAILLE_POOL_PAR_DEFAUT, 1, 1000);
        int attenteMs = config.entier("db.pool.attenteMaxMs", (int) PostgresFabrique.ATTENTE_MAX_MS, 1, 600_000);
        FabriqueRepositories fabrique = switch (type) {
            case "postgresql" -> new PostgresFabrique(
                    config.texte("db.url"),
                    config.texte("db.utilisateur"),
                    config.texte("db.motdepasse", ""),
                    taillePool, attenteMs);
            case "sqlite" -> new SqliteFabrique(config.texte("db.url"), taillePool, attenteMs);
            case "memoire" -> new MemoireFabrique();
            default -> throw new IllegalArgumentException(
                    "db.type non pris en charge : '" + type + "' (valeurs possibles : postgresql, sqlite, memoire)");
        };
        if (fabrique instanceof com.medmon.persistance.jdbc.FabriqueJdbc jdbc && config.booleen("db.chiffrement", false)) {
            jdbc.utiliserChiffrement(chiffreur(config));
        }
        return fabrique;
    }

    /** Clé donnée directement (MEDMON_DB_CHIFFREMENT_CLE), sinon lue dans le fichier de clé, créé au premier lancement. */
    private static com.medmon.securite.ChiffreurDonnees chiffreur(Configuration config) {
        String cle = config.texte("db.chiffrement.cle", "");
        return cle.isBlank()
                ? com.medmon.securite.ChiffreurDonnees.depuisFichier(java.nio.file.Path.of(config.texte("db.chiffrement.fichierCle")))
                : com.medmon.securite.ChiffreurDonnees.depuisBase64(cle);
    }

    /**
     * Repository des mesures à utiliser par le pipeline : celui de la base (mode {@code directe})
     * ou un {@link EcrivainParLots} devant lui (mode {@code lots}, par défaut).
     */
    public static MesureRepository ecritureMesures(Configuration config, FabriqueRepositories fabrique) {
        String mode = config.texte("db.ecriture.mode", "lots").toLowerCase(Locale.ROOT);
        return switch (mode) {
            case "directe" -> fabrique.mesures();
            case "lots" -> new EcrivainParLots(fabrique.mesures(),
                    config.entier("db.lots.taille", 500, 1, 100_000),
                    config.entier("db.lots.delaiMaxMs", 200, 1, 60_000),
                    config.entier("db.lots.capaciteFile", 300_000, 1, 10_000_000));
            default -> throw new IllegalArgumentException("db.ecriture.mode inconnu : " + mode + " (directe ou lots)");
        };
    }
}
