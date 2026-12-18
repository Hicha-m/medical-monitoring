package com.medmon.simulateur;

import com.medmon.config.Configuration;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.logging.Logger;

/**
 * Lance {@code simulateur.nombreAppareils} appareils simulés en parallèle (un thread virtuel chacun),
 * qui envoient leurs mesures au serveur {@code simulateur.hote:reception.port} en TLS.
 * <p>Usage : {@code java -cp ... com.medmon.simulateur.Simulateur [chemin/config.properties]}
 */
public final class Simulateur {
    private static final Logger JOURNAL = Logger.getLogger(Simulateur.class.getName());
    static final Duration DELAI_RECONNEXION = Duration.ofSeconds(2);

    private Simulateur() {}

    public static void main(String[] args) throws Exception {
        Path fichierExterne = args.length > 0 ? Path.of(args[0]) : null;
        Configuration config = Configuration.charger(fichierExterne);

        SSLContext contexte = contexteSsl(Path.of(config.texte("tls.truststore")),
                config.texte("tls.truststore.motdepasse").toCharArray());
        String hote = config.texte("simulateur.hote");
        int port = config.entier("reception.port");
        int nombre = config.entier("simulateur.nombreAppareils");
        Duration periode = Duration.ofMillis(config.entier("simulateur.periodeMs"));
        double probabilite = config.decimal("simulateur.probabiliteAnomalie");

        List<AppareilSimule> appareils = new ArrayList<>();
        Random graines = new Random();
        for (int i = 1; i <= nombre; i++) {
            GenerateurParametre generateur = new GenerateurFrequenceCardiaque(new Random(graines.nextLong()), probabilite);
            appareils.add(new AppareilSimule(
                    String.format("APP-%d", 100 + i), String.format("PAT-%03d", i), Integer.toString(100 + i),
                    generateur, contexte.getSocketFactory(), hote, port, periode, DELAI_RECONNEXION));
        }

        JOURNAL.info(() -> "Simulateur : " + nombre + " appareils vers " + hote + ":" + port
                + ", une mesure toutes les " + periode.toMillis() + " ms");
        List<Thread> threads = new ArrayList<>();
        for (AppareilSimule a : appareils) {
            threads.add(Thread.ofVirtual().name(a.appareilId()).start(a));
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> appareils.forEach(AppareilSimule::arreter)));
        for (Thread t : threads) t.join();
    }

    /** Contexte TLS client qui fait confiance au truststore PKCS12 donné (délègue à {@link com.medmon.reception.ContexteTls}). */
    static SSLContext contexteSsl(Path truststore, char[] motDePasse) throws IOException, GeneralSecurityException {
        return com.medmon.reception.ContexteTls.client(truststore, motDePasse);
    }
}
