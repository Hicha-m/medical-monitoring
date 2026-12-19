package com.medmon.simulateur;

import com.medmon.modele.TypeParametre;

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

        java.util.function.Function<String, SSLContext> contextes = contextesAppareils(config);
        String hote = config.texte("simulateur.hote");
        int port = config.entier("reception.port");
        int nombre = config.entier("simulateur.nombreAppareils", 1, 1_000_000);
        Duration periode = Duration.ofMillis(config.entier("simulateur.periodeMs", 10, 3_600_000));
        double probabilite = config.decimal("simulateur.probabiliteAnomalie", 0, 1);
        int premier = config.entier("simulateur.premierPatient", 1, 1, 1_000_000);
        Duration reconnexion = Duration.ofMillis(
                config.entier("simulateur.delaiReconnexionMs", (int) DELAI_RECONNEXION.toMillis(), 10, 600_000));

        java.util.Map<TypeParametre, Duration> periodes = periodes(config, periode);
        List<AppareilSimule> appareils = creerAppareils(contextes, hote, port, nombre, premier, periodes,
                reconnexion, probabilite, new Random());

        JOURNAL.info(() -> "Simulateur : " + nombre + " appareils vers " + hote + ":" + port + ", paramètres "
                + periodes.entrySet().stream().map(e -> e.getKey().name() + " toutes les " + e.getValue().toMillis() + " ms")
                        .collect(java.util.stream.Collectors.joining(", ")));
        List<Thread> threads = new ArrayList<>();
        for (AppareilSimule a : appareils) {
            threads.add(Thread.ofVirtual().name(a.appareilId()).start(a));
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> appareils.forEach(AppareilSimule::arreter)));
        for (Thread t : threads) t.join();
    }

    /**
     * Contexte TLS de chaque appareil : il vérifie le serveur avec l'autorité (tls.truststore) et présente
     * son propre certificat (simulateur.certificats=individuels) ou le certificat commun.
     */
    static java.util.function.Function<String, SSLContext> contextesAppareils(Configuration config) {
        Path confiance = Path.of(config.texte("tls.truststore"));
        char[] mdp = config.texte("tls.truststore.motdepasse").toCharArray();
        Path dossier = Path.of(config.texte("simulateur.dossierCertificats", "certs/appareils"));
        if (config.choix("simulateur.certificats", "individuels", "commun").equals("commun")) {
            SSLContext commun = com.medmon.reception.ContexteTls.client(confiance, mdp, dossier.resolve("commun.p12"), mdp);
            return id -> commun;
        }
        return id -> {
            Path fichier = dossier.resolve(id + ".p12");
            if (!Files.exists(fichier)) {
                throw new IllegalStateException("certificat introuvable pour " + id + " : " + fichier
                        + " (scripts/generer-certificat.sh <nombre d'appareils>, ou simulateur.certificats=commun)");
            }
            return com.medmon.reception.ContexteTls.client(confiance, mdp, fichier, mdp);
        };
    }

    /**
     * Paramètres envoyés par chaque appareil (clé simulateur.parametres) et leur période
     * (simulateur.periodeMs.&lt;TYPE&gt;, sinon simulateur.periodeMs), dans l'ordre de la liste.
     */
    public static java.util.Map<TypeParametre, Duration> periodes(Configuration config, Duration parDefaut) {
        java.util.Map<TypeParametre, Duration> r = new java.util.LinkedHashMap<>();
        for (String nom : config.texte("simulateur.parametres", "FREQUENCE_CARDIAQUE").split(",")) {
            if (nom.isBlank()) continue;
            TypeParametre t = TypeParametre.valueOf(nom.strip());
            String cle = "simulateur.periodeMs." + t.name();
            r.put(t, config.texte(cle, "").isBlank() ? parDefaut : Duration.ofMillis(config.entier(cle, 10, 3_600_000)));
        }
        if (r.containsKey(TypeParametre.PRESSION_DIASTOLIQUE) && !r.containsKey(TypeParametre.PRESSION_SYSTOLIQUE)) {
            throw new IllegalArgumentException("PRESSION_DIASTOLIQUE exige PRESSION_SYSTOLIQUE (même brassard)");
        }
        if (r.containsKey(TypeParametre.PRESSION_DIASTOLIQUE)) {   // la diastolique suit la systolique, même période
            r.remove(TypeParametre.PRESSION_DIASTOLIQUE);
            java.util.Map<TypeParametre, Duration> ordonne = new java.util.LinkedHashMap<>();
            r.forEach((t, d) -> {
                ordonne.put(t, d);
                if (t == TypeParametre.PRESSION_SYSTOLIQUE) ordonne.put(TypeParametre.PRESSION_DIASTOLIQUE, d);
            });
            r = ordonne;
        }
        return r;
    }

    /** Générateurs d'un patient pour les paramètres demandés (la diastolique suit la systolique). */
    static List<AppareilSimule.Voie> voies(java.util.Map<TypeParametre, Duration> periodes, Random graine, double probabilite) {
        List<AppareilSimule.Voie> voies = new ArrayList<>();
        GenerateurVital systolique = null;
        for (var e : periodes.entrySet()) {
            Random r = new Random(graine.nextLong());
            GenerateurParametre g = switch (e.getKey()) {
                case FREQUENCE_CARDIAQUE -> new GenerateurFrequenceCardiaque(r, probabilite);
                case SATURATION_OXYGENE -> new GenerateurVital(GenerateurVital.SATURATION, r, probabilite);
                case PRESSION_SYSTOLIQUE -> systolique = new GenerateurVital(GenerateurVital.SYSTOLIQUE, r, probabilite);
                case PRESSION_DIASTOLIQUE -> new GenerateurDiastolique(systolique, r);
                case FREQUENCE_RESPIRATOIRE -> new GenerateurVital(GenerateurVital.RESPIRATION, r, probabilite);
                case TEMPERATURE -> new GenerateurVital(GenerateurVital.TEMPERATURE, r, probabilite);
            };
            voies.add(new AppareilSimule.Voie(g, e.getValue()));
        }
        return voies;
    }

    /** Crée {@code nombre} appareils multiparamètres (sans les lancer). */
    public static List<AppareilSimule> creerAppareils(java.util.function.Function<String, SSLContext> contextes,
                                                      String hote, int port, int nombre, int premier,
                                                      java.util.Map<TypeParametre, Duration> periodes, Duration reconnexion,
                                                      double probabilite, Random graines) {
        List<AppareilSimule> appareils = new ArrayList<>();
        for (int i = premier; i < premier + nombre; i++) {
            String id = String.format("APP-%d", 100 + i);
            appareils.add(new AppareilSimule(id, String.format("PAT-%03d", i), Integer.toString(100 + i),
                    voies(periodes, new Random(graines.nextLong()), probabilite), contextes.apply(id).getSocketFactory(),
                    hote, port, reconnexion));
        }
        return appareils;
    }

    /** Crée {@code nombre} appareils qui partagent le même contexte TLS (sans les lancer). */
    public static List<AppareilSimule> creerAppareils(SSLContext contexte, String hote, int port, int nombre, int premier,
                                                      Duration periode, Duration reconnexion, double probabilite,
                                                      Random graines) {
        return creerAppareils(id -> contexte, hote, port, nombre, premier, periode, reconnexion, probabilite, graines);
    }

    /** Crée {@code nombre} appareils pour les patients {@code premier}, {@code premier + 1}... (sans les lancer). */
    public static List<AppareilSimule> creerAppareils(java.util.function.Function<String, SSLContext> contextes,
                                                      String hote, int port, int nombre, int premier,
                                                      Duration periode, Duration reconnexion, double probabilite,
                                                      Random graines) {
        List<AppareilSimule> appareils = new ArrayList<>();
        for (int i = premier; i < premier + nombre; i++) {
            GenerateurParametre generateur = new GenerateurFrequenceCardiaque(new Random(graines.nextLong()), probabilite);
            String id = String.format("APP-%d", 100 + i);
            appareils.add(new AppareilSimule(id, String.format("PAT-%03d", i), Integer.toString(100 + i),
                    generateur, contextes.apply(id).getSocketFactory(), hote, port, periode, reconnexion));
        }
        return appareils;
    }

    /** Contexte TLS client qui fait confiance au truststore PKCS12 donné (délègue à {@link com.medmon.reception.ContexteTls}). */
    static SSLContext contexteSsl(Path truststore, char[] motDePasse) throws IOException, GeneralSecurityException {
        return com.medmon.reception.ContexteTls.client(truststore, motDePasse);
    }
}
