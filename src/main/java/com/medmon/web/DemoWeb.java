package com.medmon.web;

import com.medmon.config.Configuration;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lance le tableau de bord seul, sans base ni réception d'appareils : repositories en mémoire
 * et mesures factices (6 chambres) publiées chaque seconde, avec de temps en temps un épisode
 * de tachycardie ou de bradycardie qui ouvre puis ferme une alerte.
 * <p>
 * Usage : {@code java -cp target/classes com.medmon.web.DemoWeb [port] [keystore] [motDePasse]}
 * (par défaut : web.port de la configuration, certs/serveur.p12, changeit).
 */
public final class DemoWeb {
    private static final int NOMBRE_CHAMBRES = 6;
    private static final double PROBABILITE_EPISODE = 0.006;

    private DemoWeb() {}

    public static void main(String[] args) throws Exception {
        Configuration config = Configuration.charger(Path.of("config.properties"));
        int port = args.length > 0 ? Integer.parseInt(args[0]) : config.entier("web.port");
        Path keystore = Path.of(args.length > 1 ? args[1] : config.texte("tls.keystore"));
        char[] motDePasse = (args.length > 2 ? args[2] : config.texte("tls.keystore.motdepasse")).toCharArray();
        Seuil seuil = config.seuils().getOrDefault(TypeParametre.FREQUENCE_CARDIAQUE,
                new Seuil(TypeParametre.FREQUENCE_CARDIAQUE, 60, 100));

        MesuresMemoire mesures = new MesuresMemoire();
        AlertesMemoire alertes = new AlertesMemoire();
        ServeurWeb serveur = new ServeurWeb(port, ServeurWeb.chargerContexteSsl(keystore, motDePasse), mesures, alertes);
        serveur.definirSeuils(config::seuils);

        List<ChambreSimulee> chambres = new ArrayList<>();
        Random alea = new Random();
        for (int i = 1; i <= NOMBRE_CHAMBRES; i++) {
            chambres.add(new ChambreSimulee("APP-" + (100 + i), "PAT-%03d".formatted(i), String.valueOf(100 + i),
                    62 + alea.nextDouble() * 22, alea));
        }
        // Deux minutes d'historique pour que les courbes soient remplies dès l'ouverture de la page.
        Instant maintenant = Instant.now();
        for (int s = 120; s > 0; s--) {
            for (ChambreSimulee c : chambres) mesures.enregistrer(c.mesureSuivante(maintenant.minusSeconds(s), false));
        }

        serveur.demarrer();
        DiffuseurSse diffuseur = serveur.diffuseur();
        Map<String, Alerte> alertesOuvertes = new HashMap<>();

        ScheduledExecutorService horloge = Executors.newSingleThreadScheduledExecutor();
        horloge.scheduleAtFixedRate(() -> {
            try {
                Instant t = Instant.now();
                for (ChambreSimulee c : chambres) {
                    Mesure m = c.mesureSuivante(t, true);
                    mesures.enregistrer(m);
                    diffuseur.publierMesure(m);
                    Alerte ouverte = alertesOuvertes.get(c.patientId);
                    if (ouverte == null && seuil.estHorsPlage(m.valeur())) {
                        NiveauAlerte niveau = m.valeur() > seuil.max() ? NiveauAlerte.HAUTE : NiveauAlerte.BASSE;
                        Alerte a = alertes.ouvrir(new Alerte(null, c.patientId, c.chambre, m.type(), niveau,
                                m.valeur(), t, null));
                        alertesOuvertes.put(c.patientId, a);
                        diffuseur.publierAlerte(a);
                    } else if (ouverte != null && !seuil.estHorsPlage(m.valeur())) {
                        Alerte fermee = ouverte.fermee(t);
                        alertes.fermer(fermee);
                        alertesOuvertes.remove(c.patientId);
                        diffuseur.publierAlerte(fermee);
                    }
                }
            } catch (RuntimeException e) {
                e.printStackTrace();
            }
        }, 1, 1, TimeUnit.SECONDS);

        CountDownLatch arret = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            horloge.shutdownNow();
            serveur.close();
            arret.countDown();
        }));
        System.out.println("Démo du tableau de bord : https://localhost:" + serveur.port() + "/  (Ctrl+C pour arrêter)");
        arret.await();
    }

    /** Fréquence cardiaque réaliste : marche aléatoire autour d'une valeur de repos, avec épisodes. */
    private static final class ChambreSimulee {
        final String appareilId, patientId, chambre;
        final double repos;
        final Random alea;
        double fc;
        double cible;
        int secondesEpisode;

        ChambreSimulee(String appareilId, String patientId, String chambre, double repos, Random alea) {
            this.appareilId = appareilId;
            this.patientId = patientId;
            this.chambre = chambre;
            this.repos = repos;
            this.alea = alea;
            this.fc = repos;
            this.cible = repos;
        }

        Mesure mesureSuivante(Instant t, boolean episodesPermis) {
            if (secondesEpisode > 0) {
                if (--secondesEpisode == 0) cible = repos;
            } else if (episodesPermis && alea.nextDouble() < PROBABILITE_EPISODE) {
                secondesEpisode = 12 + alea.nextInt(18);
                cible = alea.nextBoolean() ? 118 + alea.nextDouble() * 22 : 42 + alea.nextDouble() * 10;
            }
            // Rapprochement progressif de la cible + petite variabilité battement à battement.
            fc += (cible - fc) * 0.2 + alea.nextGaussian() * 1.2;
            fc = Math.max(30, Math.min(200, fc));
            return new Mesure(appareilId, patientId, chambre, TypeParametre.FREQUENCE_CARDIAQUE,
                    Math.round(fc), t);
        }
    }

    /** Mesures en mémoire (démo et tests), purgées au-delà d'une heure. */
    static final class MesuresMemoire implements MesureRepository {
        private final ConcurrentLinkedDeque<Mesure> liste = new ConcurrentLinkedDeque<>();

        @Override
        public void enregistrer(Mesure mesure) {
            liste.addLast(mesure);
            Instant limite = Instant.now().minusSeconds(3600);
            while (!liste.isEmpty() && liste.peekFirst().horodatage().isBefore(limite)) liste.pollFirst();
        }

        @Override
        public List<Mesure> historique(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
            return liste.stream()
                    .filter(m -> m.patientId().equals(patientId) && m.type() == type)
                    .filter(m -> !m.horodatage().isBefore(depuis) && !m.horodatage().isAfter(jusqua))
                    .sorted((a, b) -> a.horodatage().compareTo(b.horodatage()))
                    .toList();
        }
    }

    /** Alertes en mémoire (démo et tests). */
    static final class AlertesMemoire implements AlerteRepository {
        private final AtomicLong sequence = new AtomicLong();
        private final Map<Long, Alerte> toutes = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public Alerte ouvrir(Alerte alerte) {
            Alerte a = alerte.avecId(sequence.incrementAndGet());
            toutes.put(a.id(), a);
            return a;
        }

        @Override
        public void fermer(Alerte alerte) {
            toutes.put(alerte.id(), alerte);
        }

        @Override
        public List<Alerte> actives() {
            return toutes.values().stream().filter(Alerte::estActive)
                    .sorted((a, b) -> a.debut().compareTo(b.debut())).toList();
        }

        @Override
        public List<Alerte> recentes(Instant depuis) {
            return toutes.values().stream().filter(a -> a.estActive() || !a.debut().isBefore(depuis))
                    .sorted((a, b) -> b.debut().compareTo(a.debut())).toList();
        }
    }
}
