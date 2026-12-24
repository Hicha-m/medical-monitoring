package com.medmon.web;

import com.medmon.diffusion.DiffuseurEvenements;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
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
 * Un commentaire {@code : ping} part régulièrement pour garder les connexions ouvertes
 * (proxys) et détecter les clients partis. Un client dont l'écriture échoue est retiré.
 *
 * <h2>Un navigateur lent ne doit ralentir personne (décision D-07)</h2>
 * Avec {@code capaciteFile > 0} (par défaut), publier un événement ne fait que le déposer dans la file
 * de chaque client ; un thread système par client (P-13 : virtuel, il figerait un cœur
 * entier sur un navigateur lent) écrit sur le réseau, en regroupant les événements en
 * attente dans un seul envoi. Si un client accumule plus de {@code capaciteFile} événements (onglet gelé,
 * réseau saturé), il est déconnecté ; le navigateur se reconnecte seul et relit les alertes actives.
 * Avec {@code capaciteFile = 0}, l'écriture est synchrone dans le thread qui publie (ancien comportement,
 * conservé pour la mesure comparative : un client lent bloque alors la réception de tous les appareils).
 * Thread-safe : appelé en parallèle par le pipeline de traitement.
 */
public final class DiffuseurSse implements DiffuseurEvenements, AutoCloseable {
    private static final Logger LOG = Logger.getLogger(DiffuseurSse.class.getName());
    static final long PERIODE_PING_SECONDES = 15;
    static final String PING = ": ping\n\n";
    public static final int CAPACITE_PAR_DEFAUT = 20_000;
    public static final int CLIENTS_MAX_PAR_DEFAUT = 50;

    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService minuterie;
    private final int capaciteFile;
    private final int clientsMax;
    private final AtomicLong clientsTropLents = new AtomicLong();
    private final AtomicLong evenementsPublies = new AtomicLong();

    public DiffuseurSse() {
        this(CAPACITE_PAR_DEFAUT, PERIODE_PING_SECONDES, CLIENTS_MAX_PAR_DEFAUT);
    }

    public DiffuseurSse(int capaciteFile, long periodePingSecondes, int clientsMax) {
        if (capaciteFile < 0) throw new IllegalArgumentException("capaciteFile < 0");
        this.capaciteFile = capaciteFile;
        this.clientsMax = clientsMax;
        minuterie = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .name("sse-ping").daemon(true).factory());
        minuterie.scheduleAtFixedRate(this::envoyerPing,
                periodePingSecondes, periodePingSecondes, TimeUnit.SECONDS);
    }

    /** Texte exact d'un événement SSE. */
    static String evenement(String nom, String json) {
        return "event: " + nom + "\ndata: " + json + "\n\n";
    }

    /** Dernières minutes de toutes les courbes (chargement de la page en une requête), null = non tenue. */
    private volatile FenetreRecente fenetre;

    public void definirFenetre(FenetreRecente fenetre) { this.fenetre = fenetre; }

    @Override
    public void publierMesure(Mesure mesure) {
        FenetreRecente f = fenetre;
        if (f != null) f.ajouter(mesure);   // même sans navigateur connecté : la page suivante en aura besoin
        diffuser(evenement("mesure", Json.mesure(mesure)));
    }

    @Override
    public void publierAlerte(Alerte alerte) {
        diffuser(evenement("alerte", Json.alerte(alerte)));
    }

    @Override
    public void deplacerPatient(String patientId, String chambre, String appareilId) {
        FenetreRecente f = fenetre;
        if (f != null) f.deplacerPatient(patientId, chambre, appareilId);
    }

    /** Un soignant a pris une alerte en compte : tous les écrans l'affichent aussitôt. */
    public void publierAcquittement(com.medmon.modele.Acquittement a) {
        diffuser(evenement("acquittement", Json.acquittement(a)));
    }

    /** Événement quelconque (séjours : « sejour », « sortie ») ; {@code json} doit déjà être du JSON valide. */
    public void publier(String nom, String json) {
        diffuser(evenement(nom, json));
    }

    void envoyerPing() {
        diffuser(PING);
    }

    private void diffuser(String texte) {
        if (clients.isEmpty()) return;
        evenementsPublies.incrementAndGet();
        byte[] octets = texte.getBytes(StandardCharsets.UTF_8);
        for (Client c : clients) {
            if (!c.deposer(octets)) retirer(c);
        }
    }

    /**
     * Inscrit un flux de sortie (en-têtes HTTP déjà envoyés) ; le client reçoit les événements suivants.
     * Renvoie null si le nombre maximal de clients est atteint.
     */
    public Client inscrire(OutputStream sortie) {
        if (clients.size() >= clientsMax) {
            LOG.warning("connexion SSE refusée : " + clientsMax + " navigateurs déjà connectés (sse.clientsMax)");
            return null;
        }
        Client c = new Client(sortie, capaciteFile, this);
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

    /** Clients déconnectés parce qu'ils ne lisaient pas assez vite. */
    public long clientsTropLents() { return clientsTropLents.get(); }

    public long evenementsPublies() { return evenementsPublies.get(); }

    /** Plus grand nombre d'événements en attente parmi les clients connectés. */
    public int retardMax() {
        int max = 0;
        for (Client c : clients) max = Math.max(max, c.enAttente());
        return max;
    }

    /** Arrête les pings et libère tous les clients (leurs requêtes HTTP se terminent). */
    @Override
    public void close() {
        minuterie.shutdownNow();
        for (Client c : clients) retirer(c);
    }

    /** Un navigateur connecté. */
    public static final class Client {
        private final OutputStream sortie;
        private final ReentrantLock verrou = new ReentrantLock();
        private final CountDownLatch fin = new CountDownLatch(1);
        private final BlockingQueue<byte[]> file;
        private final DiffuseurSse diffuseur;
        private final Thread ecrivain;
        /** Dernier événement réellement écrit (voir attendreVidage). */
        private volatile byte[] dernierEcrit;
        private final java.util.concurrent.atomic.AtomicBoolean tropLent = new java.util.concurrent.atomic.AtomicBoolean();

        private Client(OutputStream sortie, int capacite, DiffuseurSse diffuseur) {
            this.sortie = sortie;
            this.diffuseur = diffuseur;
            this.file = capacite > 0 ? new ArrayBlockingQueue<>(capacite) : null;
            this.ecrivain = capacite > 0
                    ? Thread.ofPlatform().daemon(true).name("sse-client").start(this::boucleEcriture) : null;
        }

        /** Dépose (ou écrit, en mode synchrone) ; renvoie false si le client est parti ou trop lent. */
        boolean deposer(byte[] octets) {
            if (fin.getCount() == 0) return false;
            if (file == null) return ecrire(octets);
            if (file.offer(octets)) return true;
            if (tropLent.compareAndSet(false, true)) {   // compté une seule fois, même si plusieurs threads publient
                diffuseur.clientsTropLents.incrementAndGet();
                LOG.warning("client SSE trop lent (" + file.size() + " événements en attente) : déconnecté");
            }
            return false;
        }

        int enAttente() { return file == null ? 0 : file.size(); }

        private void boucleEcriture() {
            List<byte[]> paquet = new ArrayList<>();
            try {
                while (fin.getCount() > 0) {
                    byte[] premier = file.poll(1, TimeUnit.SECONDS);
                    if (premier == null) continue;
                    paquet.add(premier);
                    file.drainTo(paquet, 1000);
                    verrou.lock();
                    try {
                        for (byte[] o : paquet) sortie.write(o);
                        sortie.flush();
                    } finally {
                        verrou.unlock();
                    }
                    dernierEcrit = paquet.getLast();
                    paquet.clear();
                }
            } catch (IOException e) {
                LOG.log(Level.FINE, "client SSE déconnecté", e);
                diffuseur.retirer(this);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** Écrit et vide le tampon ; renvoie false si le client est parti. */
        private boolean ecrire(byte[] octets) {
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
            if (ecrivain != null) ecrivain.interrupt();
        }

        /** Bloque le thread (virtuel) de la requête jusqu'à la déconnexion ou l'arrêt du serveur. */
        public void attendreFin() throws InterruptedException {
            fin.await();
        }

        /**
         * Pour les tests : attend que tout ce qui est déposé soit écrit (au plus {@code ms}). Une file vide ne suffit pas :
         * le dernier paquet peut en être sorti sans être encore écrit. On dépose donc un repère vide et on attend son tour.
         */
        void attendreVidage(long ms) throws InterruptedException {
            if (file == null) return;
            long limite = System.currentTimeMillis() + ms;
            byte[] repere = new byte[0];
            if (!file.offer(repere, ms, TimeUnit.MILLISECONDS)) return;
            while (dernierEcrit != repere && fin.getCount() > 0 && System.currentTimeMillis() < limite) Thread.sleep(5);
        }
    }
}
