package com.medmon.web;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Threads des serveurs HTTPS (poste et régie) : des threads <b>système</b>, pas virtuels (docs/performances.md, P-13).
 * <p>
 * Le serveur HTTPS du JDK 21 lit et écrit le réseau dans un bloc {@code synchronized} ({@code SSLStreams}). Un thread
 * virtuel qui attend là garde son thread porteur, et il n'y a qu'un porteur par cœur. Sur le VPS (2 cœurs), deux
 * connexions ouvertes d'avance par un navigateur, sans requête, suffisaient à figer tout le programme : pages,
 * réception des appareils et alertes. Avec des threads système, une connexion muette n'occupe que le sien.
 */
public final class ExecuteurWeb {
    /** Largement au-dessus des écrans connectés (sse.clientsMax = 50). Au-delà, le serveur ferme la connexion. */
    static final int THREADS_MAX = 400;
    /** Une requête dont l'envoi dure plus longtemps est abandonnée : son thread est rendu. */
    private static final String REQUETE_MAX_SECONDES = "30";

    private ExecuteurWeb() {}

    /** À appeler avant la création du premier serveur HTTP : le JDK ne lit ces réglages qu'une fois. */
    public static void preparerServeurHttp() {
        if (System.getProperty("sun.net.httpserver.maxReqTime") == null) {
            System.setProperty("sun.net.httpserver.maxReqTime", REQUETE_MAX_SECONDES);
        }
    }

    public static ExecutorService creer(String nom) {
        return new ThreadPoolExecutor(0, THREADS_MAX, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().daemon(true).name(nom + "-", 0).factory());
    }
}
