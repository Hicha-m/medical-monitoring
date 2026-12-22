package com.medmon.app;

import com.medmon.config.Configuration;
import com.medmon.config.ConfigurationInvalideException;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Programme unique du poste de surveillance : reçoit les mesures des appareils (sockets TLS),
 * lève les alertes, enregistre l'historique et sert le tableau de bord (HTTPS + SSE).
 * <p>Usage : {@code java -cp ... com.medmon.app.Application [config.properties]}
 */
public final class Application {

    public static void main(String[] args) throws Exception {
        PosteSurveillance poste;
        try {
            poste = new PosteSurveillance(Configuration.charger(args.length > 0 ? Path.of(args[0]) : null));
        } catch (ConfigurationInvalideException e) {
            System.err.println(e.getMessage());
            System.exit(2);
            return;
        }
        poste.demarrer();

        System.out.printf("Tableau de bord : https://localhost:%d/%n", poste.portWeb());
        System.out.printf("Réception des appareils : port %d (TLS)%n", poste.portReception());
        System.out.printf("État de fonctionnement : https://localhost:%d/api/sante%n", poste.portWeb());
        System.out.printf("Administration (compte admin) : https://localhost:%d/admin.html%n", poste.portWeb());

        CountDownLatch arret = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            poste.close();
            arret.countDown();
        }));
        arret.await();
    }
}
