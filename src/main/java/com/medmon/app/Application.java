package com.medmon.app;

import com.medmon.config.Configuration;
import com.medmon.persistance.FabriqueRepositories;
import com.medmon.persistance.Persistance;
import com.medmon.reception.ContexteTls;
import com.medmon.reception.ServeurReception;
import com.medmon.traitement.MoteurAlertes;
import com.medmon.traitement.PipelineTraitement;
import com.medmon.web.ServeurWeb;

import javax.net.ssl.SSLContext;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Programme unique du poste de surveillance : reçoit les mesures des appareils (sockets TLS),
 * lève les alertes, enregistre l'historique et sert le tableau de bord (HTTPS + SSE).
 * <p>Usage : {@code java -cp ... com.medmon.app.Application [config.properties]}
 */
public final class Application {

    public static void main(String[] args) throws Exception {
        Configuration config = Configuration.charger(args.length > 0 ? Path.of(args[0]) : null);

        FabriqueRepositories repositories = Persistance.creer(config);
        repositories.initialiserSchema();

        SSLContext tls = ContexteTls.serveur(Path.of(config.texte("tls.keystore")),
                config.texte("tls.keystore.motdepasse").toCharArray());

        ServeurWeb web = new ServeurWeb(config.entier("web.port"), tls,
                repositories.mesures(), repositories.alertes());
        web.demarrer();

        MoteurAlertes moteur = new MoteurAlertes(config.seuils());
        // Reprise après redémarrage : les alertes encore ouvertes en base redeviennent suivies.
        for (var doublon : moteur.restaurer(repositories.alertes().actives())) {
            repositories.alertes().fermer(doublon.fermee(java.time.Instant.now()));
        }
        web.definirSeuils(moteur::seuils);
        PipelineTraitement pipeline = new PipelineTraitement(moteur,
                repositories.mesures(), repositories.alertes(), web.diffuseur());

        ServeurReception reception = new ServeurReception(config.entier("reception.port"), tls, pipeline);
        reception.demarrer();

        System.out.printf("Tableau de bord : https://localhost:%d/%n", web.port());
        System.out.printf("Réception des appareils : port %d (TLS)%n", reception.port());

        CountDownLatch arret = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            reception.close();
            web.close();
            repositories.close();
            arret.countDown();
        }));
        arret.await();
    }
}
