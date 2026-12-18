package com.medmon.persistance.postgres;

import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.FabriqueRepositories;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.PersistanceException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Statement;

/**
 * Fabrique des repositories PostgreSQL (JDBC pur).
 *
 * <h2>Gestion des connexions</h2>
 * Plusieurs appareils enregistrent leurs mesures en parallèle, chacun depuis son propre thread.
 * Une {@link java.sql.Connection} JDBC ne doit pas être utilisée par deux threads à la fois ;
 * deux solutions simples étaient possibles :
 * <ul>
 *   <li>une connexion par opération : correct mais coûteux (connexion TCP + authentification
 *       pour chaque mesure, soit plusieurs par seconde) ;</li>
 *   <li>un petit pool maison de taille fixe ({@link PoolConnexions}) : une file bloquante de
 *       connexions, chaque opération en emprunte une et la rend. Les connexions sont réutilisées,
 *       le nombre de connexions ouvertes sur le serveur est borné, et une connexion cassée est
 *       remplacée automatiquement.</li>
 * </ul>
 * Le pool est retenu : à peine plus de code, et il évite de saturer PostgreSQL quand le nombre
 * d'appareils augmente. Les deux repositories partagent le même pool et sont thread-safe
 * (aucun état mutable hors du pool).
 *
 * <p>Le constructeur n'ouvre aucune connexion : la première est ouverte à la première opération
 * (typiquement {@link #initialiserSchema()}), qui échoue avec une {@link PersistanceException}
 * si la base est injoignable.</p>
 */
public final class PostgresFabrique implements FabriqueRepositories {
    /** Nombre maximal de connexions simultanées vers PostgreSQL. */
    public static final int TAILLE_POOL_PAR_DEFAUT = 8;
    /** Attente maximale d'une connexion libre avant d'abandonner l'opération. */
    public static final long ATTENTE_MAX_MS = 10_000;

    private static final String SCRIPT_SCHEMA = "/sql/postgres/schema.sql";

    private final PoolConnexions pool;
    private final PostgresMesureRepository mesures;
    private final PostgresAlerteRepository alertes;

    public PostgresFabrique(String url, String utilisateur, String motDePasse) {
        this(url, utilisateur, motDePasse, TAILLE_POOL_PAR_DEFAUT);
    }

    public PostgresFabrique(String url, String utilisateur, String motDePasse, int taillePool) {
        if (url == null || !url.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("URL PostgreSQL attendue (jdbc:postgresql:...), reçu : " + url);
        }
        this.pool = new PoolConnexions(url, utilisateur, motDePasse, taillePool, ATTENTE_MAX_MS);
        this.mesures = new PostgresMesureRepository(pool);
        this.alertes = new PostgresAlerteRepository(pool);
    }

    /** Exécute schema.sql (idempotent : CREATE ... IF NOT EXISTS). */
    @Override
    public void initialiserSchema() {
        String script = lireScript();
        pool.avecConnexion("initialiser le schéma", c -> {
            // Le pilote PostgreSQL accepte plusieurs instructions séparées par ';' dans un seul execute.
            try (Statement st = c.createStatement()) {
                st.execute(script);
            }
            return null;
        });
    }

    private static String lireScript() {
        try (InputStream in = PostgresFabrique.class.getResourceAsStream(SCRIPT_SCHEMA)) {
            if (in == null) throw new PersistanceException("script introuvable dans le classpath : " + SCRIPT_SCHEMA);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new PersistanceException("script illisible : " + SCRIPT_SCHEMA, e);
        }
    }

    @Override
    public MesureRepository mesures() { return mesures; }

    @Override
    public AlerteRepository alertes() { return alertes; }

    @Override
    public void close() { pool.close(); }
}
