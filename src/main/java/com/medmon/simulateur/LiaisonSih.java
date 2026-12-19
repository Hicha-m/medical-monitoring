package com.medmon.simulateur;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Liaison du SIH simulé vers le poste (ADR 0017) : connexion TLS persistante sur le port de réception, avec le
 * certificat du SIH (CN=SIH, seul autorisé à déclarer des séjours). Les messages partent dans l'ordre.
 * <p>Reprise après coupure : à chaque connexion, la liaison vide sa file puis envoie l'état complet
 * ({@link HopitalSimule#etatPourReconnexion()} : sorties récentes, puis recensement des séjours en cours). Tout est
 * idempotent côté poste : un message rejoué ne change rien, une sortie perdue est retrouvée par le recensement.
 * Une ligne vide part toutes les {@link #VEILLE} quand rien ne se passe : le poste ferme les connexions muettes.</p>
 */
public final class LiaisonSih implements Runnable, AutoCloseable {
    private static final Logger JOURNAL = Logger.getLogger(LiaisonSih.class.getName());
    static final Duration VEILLE = Duration.ofSeconds(4);
    /** Au-delà, les plus anciens messages en attente sont jetés : le recensement de la reconnexion les remplace. */
    static final int CAPACITE = 10_000;

    private final SSLSocketFactory fabrique;
    private final String hote;
    private final int port;
    private final Duration reconnexion;
    private final Supplier<List<String>> etatComplet;
    private final BlockingQueue<String> file = new LinkedBlockingQueue<>(CAPACITE);
    private volatile boolean actif = true;
    private volatile boolean connectee;
    private volatile SSLSocket socket;
    private volatile Thread thread;

    public LiaisonSih(SSLSocketFactory fabrique, String hote, int port, Duration reconnexion,
                      Supplier<List<String>> etatComplet) {
        this.fabrique = fabrique;
        this.hote = hote;
        this.port = port;
        this.reconnexion = reconnexion;
        this.etatComplet = etatComplet;
    }

    /** Met un message en file (appelé par l'hôpital simulé) ; jamais bloquant. */
    public void envoyer(String ligne) {
        while (!file.offer(ligne)) file.poll();
    }

    public boolean connectee() { return connectee; }

    @Override
    public void run() {
        thread = Thread.currentThread();
        boolean signale = false;
        while (actif) {
            try (SSLSocket s = connecter()) {
                socket = s;
                connectee = true;
                signale = false;
                Writer sortie = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8);
                file.clear();   // remplacé par l'état complet, envoyé tout de suite
                List<String> etat = etatComplet.get();
                for (String l : etat) sortie.write(l + "\n");
                sortie.flush();
                JOURNAL.info(() -> "SIH connecté au poste " + hote + ":" + port + " (" + (etat.size() - 2) + " messages de reprise)");
                while (actif) {
                    String ligne = file.poll(VEILLE.toMillis(), TimeUnit.MILLISECONDS);
                    sortie.write(ligne == null ? "\n" : ligne + "\n");
                    sortie.flush();
                }
            } catch (IOException e) {
                if (!actif) break;
                if (!signale) {
                    JOURNAL.warning(() -> "SIH : poste injoignable ou connexion perdue (" + e.getMessage()
                            + "), nouvel essai toutes les " + reconnexion.toMillis() + " ms");
                    signale = true;
                }
            } catch (InterruptedException e) {
                break;
            } finally {
                connectee = false;
                socket = null;
            }
            try {
                Thread.sleep(reconnexion);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private SSLSocket connecter() throws IOException {
        SSLSocket s = (SSLSocket) fabrique.createSocket(hote, port);
        try {
            s.setTcpNoDelay(true);
            SSLParameters p = s.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            p.setProtocols(com.medmon.reception.ContexteTls.PROTOCOLES);
            s.setSSLParameters(p);
            s.startHandshake();
            return s;
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    @Override
    public void close() {
        actif = false;
        SSLSocket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignoree) { /* fermeture best effort */ }
        }
        Thread t = thread;
        if (t != null) t.interrupt();
    }
}
