package com.medmon.simulateur;

import com.medmon.modele.Mesure;
import com.medmon.protocole.CodecMessage;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.logging.Logger;

/**
 * Un appareil simulé au chevet d'un patient (moniteur multiparamètre) : ouvre une connexion TLS persistante vers
 * le serveur de réception et y envoie chaque paramètre à sa propre fréquence (une ligne {@link CodecMessage} par
 * mesure) : par exemple la fréquence cardiaque chaque seconde, la tension toutes les 30 s.
 * Si la connexion tombe ou si le serveur n'est pas encore lancé, l'appareil réessaie après
 * {@code delaiReconnexion}. S'exécute dans son propre thread ; {@link #arreter()} l'interrompt.
 */
public final class AppareilSimule implements Runnable {
    private static final Logger JOURNAL = Logger.getLogger(AppareilSimule.class.getName());

    private final String appareilId;
    private final String patientId;
    private final String chambre;
    /** Un paramètre mesuré par l'appareil et sa période. Les voies d'un même instant partent ensemble, dans l'ordre. */
    public record Voie(GenerateurParametre generateur, Duration periode) {}

    private final java.util.List<Voie> voies;
    private final SSLSocketFactory fabriqueSockets;
    private final String hote;
    private final int port;
    /** Plus petite période : sert au décalage de démarrage. */
    private final Duration periode;
    private final Duration delaiReconnexion;

    private final java.util.concurrent.atomic.AtomicLong envoyees = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean actif = true;
    private volatile SSLSocket socket;
    private volatile Thread thread;

    public AppareilSimule(String appareilId, String patientId, String chambre, GenerateurParametre generateur,
                          SSLSocketFactory fabriqueSockets, String hote, int port,
                          Duration periode, Duration delaiReconnexion) {
        this(appareilId, patientId, chambre, java.util.List.of(new Voie(generateur, periode)), fabriqueSockets, hote, port,
                delaiReconnexion);
    }

    public AppareilSimule(String appareilId, String patientId, String chambre, java.util.List<Voie> voies,
                          SSLSocketFactory fabriqueSockets, String hote, int port, Duration delaiReconnexion) {
        if (voies.isEmpty()) throw new IllegalArgumentException("aucun paramètre pour " + appareilId);
        this.appareilId = appareilId;
        this.patientId = patientId;
        this.chambre = chambre;
        this.voies = java.util.List.copyOf(voies);
        this.fabriqueSockets = fabriqueSockets;
        this.hote = hote;
        this.port = port;
        this.periode = voies.stream().map(Voie::periode).min(Duration::compareTo).orElseThrow();
        this.delaiReconnexion = delaiReconnexion;
    }

    public String appareilId() { return appareilId; }

    /** Mesures écrites sur la socket depuis le lancement. */
    public long mesuresEnvoyees() { return envoyees.get(); }

    @Override
    public void run() {
        thread = Thread.currentThread();
        // Décalage aléatoire au démarrage : de vrais appareils ne sont pas synchronisés à la milliseconde.
        // Sans lui, 1000 appareils enverraient tous dans la même milliseconde (pic artificiel).
        if (!attendre(Duration.ofMillis(java.util.concurrent.ThreadLocalRandom.current()
                .nextLong(Math.max(1, periode.toMillis()))))) return;
        boolean dejaSignale = false;
        while (actif) {
            boolean connecte = false;
            try (SSLSocket s = connecter()) {
                socket = s;
                connecte = true;
                dejaSignale = false;
                JOURNAL.info(() -> appareilId + " connecté à " + hote + ":" + port);
                envoyerEnBoucle(s);
            } catch (IOException e) {
                if (!actif) break;
                // On ne répète pas le message à chaque tentative tant que le serveur reste injoignable.
                if (connecte || !dejaSignale) {
                    String quoi = connecte ? " déconnecté" : " : serveur injoignable";
                    JOURNAL.warning(() -> appareilId + quoi + " (" + e.getMessage() + "), nouvelle tentative toutes les "
                            + delaiReconnexion.toMillis() + " ms");
                    dejaSignale = true;
                }
            } catch (InterruptedException e) {
                break;
            } finally {
                socket = null;
            }
            if (!actif || !attendre(delaiReconnexion)) break;
        }
        JOURNAL.info(() -> appareilId + " arrêté");
    }

    /** Arrête l'appareil : ferme la connexion et interrompt son thread. */
    public void arreter() {
        actif = false;
        SSLSocket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignoree) { /* fermeture best effort */ }
        }
        Thread t = thread;
        if (t != null) t.interrupt();
    }

    private SSLSocket connecter() throws IOException {
        SSLSocket s = (SSLSocket) fabriqueSockets.createSocket(hote, port);
        try {
            s.setTcpNoDelay(true);   // une mesure = un petit paquet, envoyé tout de suite (pas d'algorithme de Nagle)
            SSLParameters parametres = s.getSSLParameters();
            parametres.setEndpointIdentificationAlgorithm("HTTPS"); // vérifie que le certificat correspond à l'hôte
            parametres.setProtocols(com.medmon.reception.ContexteTls.PROTOCOLES);
            s.setSSLParameters(parametres);
            s.startHandshake();
            return s;
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    private void envoyerEnBoucle(SSLSocket s) throws IOException, InterruptedException {
        Writer sortie = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8);
        long debut = System.nanoTime();
        long[] prochaine = new long[voies.size()];   // échéance de chaque voie, en ns depuis debut (0 : tout de suite)
        while (actif) {
            long maintenant = System.nanoTime() - debut;
            Instant horodatage = Instant.now();
            StringBuilder lot = new StringBuilder();
            int n = 0;
            for (int i = 0; i < voies.size(); i++) {
                if (prochaine[i] > maintenant) continue;
                Voie v = voies.get(i);
                GenerateurParametre g = v.generateur();
                EtatPatient avant = g.etat();
                double valeur = g.suivante();
                journaliserChangementEtat(g, avant, g.etat(), valeur);
                lot.append(CodecMessage.encoder(new Mesure(appareilId, patientId, chambre, g.type(), valeur, horodatage)))
                   .append('\n');
                n++;
                prochaine[i] += v.periode().toNanos();
            }
            if (n > 0) {
                sortie.write(lot.toString());   // les mesures d'un même instant partent dans le même paquet
                sortie.flush();
                envoyees.addAndGet(n);
            }
            long attente = java.util.Arrays.stream(prochaine).min().orElseThrow() - (System.nanoTime() - debut);
            if (attente > 0) Thread.sleep(Duration.ofNanos(attente));
        }
    }

    private void journaliserChangementEtat(GenerateurParametre generateur, EtatPatient avant, EtatPatient apres, double valeur) {
        if (avant == apres || generateur instanceof GenerateurDiastolique) return;   // la systolique le dit déjà
        // Un épisode qui démarre est détecté après la première mesure de l'épisode ; un épisode qui
        // se termine, après sa dernière mesure.
        if (avant == EtatPatient.NORMAL) {
            JOURNAL.info(() -> String.format("%s (%s, chambre %s) : début d'épisode de %s",
                    appareilId, patientId, chambre, libelle(generateur, apres)));
        } else {
            JOURNAL.info(() -> String.format("%s (%s, chambre %s) : fin d'épisode de %s (%.0f %s)",
                    appareilId, patientId, chambre, libelle(generateur, avant), valeur, generateur.type().unite()));
        }
    }

    private static String libelle(GenerateurParametre g, EtatPatient e) {
        return g instanceof GenerateurVital v ? v.libelleEpisode(e) : e.libelle();
    }

    /** Attend le délai ; renvoie false si le thread a été interrompu. */
    private static boolean attendre(Duration delai) {
        try {
            Thread.sleep(delai);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
