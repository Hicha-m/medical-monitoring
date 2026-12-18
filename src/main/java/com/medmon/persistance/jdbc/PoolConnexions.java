package com.medmon.persistance.jdbc;

import com.medmon.persistance.PersistanceException;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Petit pool de connexions JDBC de taille fixe, sans dépendance.
 * <ul>
 *   <li>Les connexions libres attendent dans une {@link BlockingQueue} : un thread en emprunte une,
 *       l'utilise seul, puis la rend. Une connexion JDBC n'est donc jamais partagée entre deux threads.</li>
 *   <li>Création paresseuse : au plus {@code taille} connexions ouvertes ; au-delà, l'emprunteur
 *       attend qu'une connexion soit rendue (jusqu'à {@code attenteMaxMs}).</li>
 *   <li>Auto-réparation : une connexion qui a échoué et n'est plus valide (base redémarrée, réseau coupé)
 *       est fermée et retirée ; sa place libérée permet d'en recréer une au prochain emprunt.</li>
 *   <li>Toutes les connexions sont en auto-commit : chaque opération des repositories est
 *       une seule requête, aucune transaction ne reste ouverte entre deux emprunts.</li>
 * </ul>
 */
public final class PoolConnexions implements AutoCloseable {

    /** Une opération JDBC exécutée avec une connexion empruntée. */
    @FunctionalInterface
    public interface TravailSql<T> {
        T executer(Connection connexion) throws SQLException;
    }

    private final String url;
    private final String utilisateur;
    private final String motDePasse;
    private final int taille;
    private final long attenteMaxMs;
    private final BlockingQueue<Connection> libres = new LinkedBlockingQueue<>();
    private final AtomicInteger ouvertes = new AtomicInteger();
    private volatile boolean ferme;

    /** Réglage appliqué à chaque nouvelle connexion (PRAGMA SQLite par exemple). */
    @FunctionalInterface
    public interface Preparation {
        void preparer(Connection connexion) throws SQLException;
    }

    private final Preparation preparation;

    public PoolConnexions(String url, String utilisateur, String motDePasse, int taille, long attenteMaxMs) {
        this(url, utilisateur, motDePasse, taille, attenteMaxMs, c -> { });
    }

    public PoolConnexions(String url, String utilisateur, String motDePasse, int taille, long attenteMaxMs,
                          Preparation preparation) {
        if (taille < 1) throw new IllegalArgumentException("taille du pool < 1");
        this.preparation = preparation;
        this.url = url;
        this.utilisateur = utilisateur;
        this.motDePasse = motDePasse;
        this.taille = taille;
        this.attenteMaxMs = attenteMaxMs;
    }

    /** Emprunte une connexion, exécute le travail, rend la connexion (même en cas d'erreur). */
    public <T> T avecConnexion(String operation, TravailSql<T> travail) {
        Connection c = emprunter();
        boolean enErreur = false;
        try {
            return travail.executer(c);
        } catch (SQLException e) {
            enErreur = true;
            throw new PersistanceException("échec de l'opération « " + operation + " » : " + e.getMessage(), e);
        } catch (RuntimeException e) {
            enErreur = true;
            throw e;
        } finally {
            rendre(c, enErreur);
        }
    }

    private Connection emprunter() {
        long limite = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(attenteMaxMs);
        while (true) {
            if (ferme) throw new PersistanceException("pool de connexions fermé");
            Connection c = libres.poll();
            if (c != null) return c;
            // Aucune connexion libre : en ouvrir une nouvelle si la limite n'est pas atteinte.
            int n = ouvertes.get();
            if (n < taille && ouvertes.compareAndSet(n, n + 1)) {
                try {
                    return ouvrir();
                } catch (SQLException e) {
                    ouvertes.decrementAndGet();
                    throw new PersistanceException("connexion impossible à " + url + " : " + e.getMessage(), e);
                }
            }
            // Sinon attendre qu'une connexion soit rendue. Attente courte en boucle : une place peut
            // aussi se libérer quand une connexion cassée est retirée (rien n'est alors rendu à la file).
            long reste = limite - System.nanoTime();
            if (reste <= 0) {
                throw new PersistanceException("aucune connexion disponible après " + attenteMaxMs + " ms");
            }
            try {
                c = libres.poll(Math.min(reste, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new PersistanceException("attente d'une connexion interrompue", e);
            }
            if (c != null) return c;
        }
    }

    private Connection ouvrir() throws SQLException {
        Connection c = DriverManager.getConnection(url, utilisateur, motDePasse);
        try {
            c.setAutoCommit(true);
            preparation.preparer(c);
        } catch (SQLException e) {
            c.close();
            throw e;
        }
        return c;
    }

    private void rendre(Connection c, boolean apresErreur) {
        boolean garder = !ferme;
        if (garder && apresErreur) {
            // Une erreur SQL (contrainte, syntaxe) laisse la connexion utilisable ;
            // une erreur réseau non : on vérifie avant de la remettre dans le pool.
            try {
                garder = c.isValid(2);
            } catch (SQLException e) {
                garder = false;
            }
        }
        if (garder) {
            libres.offer(c);
            // close() a pu passer entre-temps : ne pas laisser de connexion orpheline.
            if (ferme && libres.remove(c)) jeter(c);
        } else {
            jeter(c);
        }
    }

    private void jeter(Connection c) {
        ouvertes.decrementAndGet();
        try {
            c.close();
        } catch (SQLException ignoree) {
            // connexion déjà inutilisable : rien à faire
        }
    }

    public int taille() { return taille; }

    /** Connexions actuellement ouvertes (libres + empruntées). */
    public int ouvertes() { return ouvertes.get(); }

    /** Ferme les connexions libres ; celles en cours d'utilisation seront fermées à leur retour. */
    @Override
    public void close() {
        ferme = true;
        Connection c;
        while ((c = libres.poll()) != null) jeter(c);
    }
}
