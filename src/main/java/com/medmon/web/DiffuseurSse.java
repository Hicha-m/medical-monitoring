package com.medmon.web;

import com.medmon.diffusion.DiffuseurEvenements;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Diffusion Server-Sent Events vers les navigateurs du tableau de bord.
 * <p>
 * Chaque événement est une ligne {@code event:} suivie d'une ligne {@code data:} contenant le JSON
 * (qui ne contient jamais de saut de ligne, ils sont échappés), puis une ligne vide.
 * Un commentaire {@code : ping} part toutes les 15 s pour garder les connexions ouvertes
 * (proxys) et détecter les clients partis. Un client dont l'écriture échoue est retiré.
 * Thread-safe : appelé en parallèle par le pipeline de traitement.
 */
public final class DiffuseurSse implements DiffuseurEvenements, AutoCloseable {
    private static final Logger LOG = Logger.getLogger(DiffuseurSse.class.getName());
    static final long PERIODE_PING_SECONDES = 15;
    static final String PING = ": ping\n\n";

    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService minuterie;

    public DiffuseurSse() {
        minuterie = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .name("sse-ping").daemon(true).factory());
        minuterie.scheduleAtFixedRate(this::envoyerPing,
                PERIODE_PING_SECONDES, PERIODE_PING_SECONDES, TimeUnit.SECONDS);
    }

    /** Texte exact d'un événement SSE. */
    static String evenement(String nom, String json) {
        return "event: " + nom + "\ndata: " + json + "\n\n";
    }

    @Override
    public void publierMesure(Mesure mesure) {
        diffuser(evenement("mesure", Json.mesure(mesure)));
    }

    @Override
    public void publierAlerte(Alerte alerte) {
        diffuser(evenement("alerte", Json.alerte(alerte)));
    }

    void envoyerPing() {
        diffuser(PING);
    }

    private void diffuser(String texte) {
        byte[] octets = texte.getBytes(StandardCharsets.UTF_8);
        for (Client c : clients) {
            if (!c.envoyer(octets)) retirer(c);
        }
    }

    /** Inscrit un flux de sortie (en-têtes HTTP déjà envoyés) ; le client reçoit les événements suivants. */
    public Client inscrire(OutputStream sortie) {
        Client c = new Client(sortie);
        clients.add(c);
        return c;
    }

    public void retirer(Client c) {
        clients.remove(c);
        c.fermer();
    }

    public int nombreClients() {
        return clients.size();
    }

    /** Arrête les pings et libère tous les clients (leurs requêtes HTTP se terminent). */
    @Override
    public void close() {
        minuterie.shutdownNow();
        for (Client c : clients) retirer(c);
    }

    /** Un navigateur connecté. Les écritures sont sérialisées par un verrou (pas de mélange d'événements). */
    public static final class Client {
        private final OutputStream sortie;
        private final ReentrantLock verrou = new ReentrantLock();
        private final CountDownLatch fin = new CountDownLatch(1);

        private Client(OutputStream sortie) {
            this.sortie = sortie;
        }

        /** Écrit et vide le tampon ; renvoie false si le client est parti. */
        boolean envoyer(byte[] octets) {
            if (fin.getCount() == 0) return false;
            verrou.lock();
            try {
                sortie.write(octets);
                sortie.flush();
                return true;
            } catch (IOException e) {
                LOG.log(Level.FINE, "client SSE déconnecté", e);
                return false;
            } finally {
                verrou.unlock();
            }
        }

        void fermer() {
            fin.countDown();
        }

        /** Bloque le thread (virtuel) de la requête jusqu'à la déconnexion ou l'arrêt du serveur. */
        public void attendreFin() throws InterruptedException {
            fin.await();
        }
    }
}
