package com.medmon.banc;

import com.medmon.config.Configuration;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.protocole.CodecMessage;
import com.medmon.reception.ContexteTls;
import com.medmon.reception.ServeurReception;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * D-11 : connexion TLS persistante (une poignée de main, puis une ligne par mesure) contre une connexion
 * TLS neuve pour chaque mesure (ce que ferait un appareil qui envoie un POST HTTPS par mesure, sans keep-alive).
 * Mesure le débit d'un appareil et le temps CPU consommé par mesure (client et serveur, même processus).
 * <p>Usage : {@code java -cp ... com.medmon.banc.BancTls [config.properties]}
 */
public final class BancTls {
    public static void main(String[] args) throws Exception {
        Configuration config = Configuration.charger(args.length > 0 ? Path.of(args[0]) : null);
        SSLContext serveurTls = ContexteTls.serveur(Path.of(config.texte("tls.keystore")),
                config.texte("tls.keystore.motdepasse").toCharArray());
        SSLContext clientTls = ContexteTls.client(Path.of(config.texte("tls.truststore")),
                config.texte("tls.truststore.motdepasse").toCharArray());
        AtomicLong recues = new AtomicLong();
        Resultats r = new Resultats("tls", "mode", "mesures", "mesures_par_s", "ms_par_mesure", "cpu_ms_par_mesure");
        try (ServeurReception serveur = new ServeurReception(0, serveurTls, m -> recues.incrementAndGet())) {
            serveur.demarrer();
            byte[] ligne = (CodecMessage.encoder(new Mesure("APP-1", "PAT-1", "101",
                    TypeParametre.FREQUENCE_CARDIAQUE, 72, Instant.now())) + "\n").getBytes(StandardCharsets.UTF_8);

            for (int essai = 0; essai < 2; essai++) {   // premier passage = chauffe de la JVM, non retenu
                // Connexion persistante
                int n = 20_000;
                long attendu = recues.get() + n;
                long cpu0 = cpu(), t0 = System.nanoTime();
                try (SSLSocket s = (SSLSocket) clientTls.getSocketFactory().createSocket("localhost", serveur.port())) {
                    s.startHandshake();
                    OutputStream out = s.getOutputStream();
                    for (int i = 0; i < n; i++) {
                        out.write(ligne);
                        out.flush();
                    }
                    while (recues.get() < attendu) Thread.sleep(1);
                }
                if (essai == 1) ajouter(r, "connexion-persistante", n, t0, cpu0);

                // Une connexion par mesure
                n = 1_000;
                attendu = recues.get() + n;
                cpu0 = cpu();
                t0 = System.nanoTime();
                for (int i = 0; i < n; i++) {
                    try (SSLSocket s = (SSLSocket) clientTls.getSocketFactory().createSocket("localhost", serveur.port())) {
                        s.startHandshake();
                        s.getOutputStream().write(ligne);
                        s.getOutputStream().flush();
                    }
                }
                while (recues.get() < attendu) Thread.sleep(1);
                if (essai == 1) ajouter(r, "connexion-par-mesure", n, t0, cpu0);
            }
        }
        r.ecrire();
    }

    private static void ajouter(Resultats r, String mode, int n, long t0, long cpu0) {
        double s = (System.nanoTime() - t0) / 1e9;
        r.ajouter(mode, n, n / s, 1000 * s / n, (cpu() - cpu0) / 1e6 / n);
    }

    /** Temps CPU total du processus, en nanosecondes. */
    private static long cpu() {
        return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
    }
}
