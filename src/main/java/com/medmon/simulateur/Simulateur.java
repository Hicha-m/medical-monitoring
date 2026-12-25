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

        activerOndes(config, appareils);
        JOURNAL.info(() -> "Simulateur : " + nombre + " appareils vers " + hote + ":" + port + ", paramètres "
                + periodes.entrySet().stream().map(e -> e.getKey().name() + " toutes les " + e.getValue().toMillis() + " ms")
                        .collect(java.util.stream.Collectors.joining(", ")));
        HopitalSimule hopital = demarrerHopital(config, appareils, periodes, contextes, hote, port, reconnexion, probabilite);
        List<Thread> threads = new ArrayList<>();
        for (AppareilSimule a : appareils) {
            threads.add(Thread.ofVirtual().name(a.appareilId()).start(a));
        }
        com.medmon.simulateur.regie.ServeurRegie regie;
        try {
            regie = demarrerRegie(config, appareils);
            if (regie != null && hopital != null) regie.relierHopital(hopital);
        } catch (RuntimeException e) {
            // La régie est un outil : les appareils simulés tournent même si elle ne peut pas démarrer.
            JOURNAL.warning(() -> "régie de la simulation non démarrée : " + e.getMessage());
            regie = null;
        }
        var regieLancee = regie;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (regieLancee != null) regieLancee.close();
            if (hopital != null) hopital.close();
            appareils.forEach(AppareilSimule::arreter);
        }));
        for (Thread t : threads) t.join();
    }

    /** Courbes ECG et pouls de chaque moniteur (simulateur.ondes.periodeMs, 0 : aucune). */
    public static void activerOndes(Configuration config, List<AppareilSimule> appareils) {
        int periode = config.entier("simulateur.ondes.periodeMs", 256, 0, 1000);
        if (periode == 0) return;
        for (AppareilSimule a : appareils) a.activerOndes(Duration.ofMillis(periode), new Random());
    }

    /**
     * Hôpital simulé (simulateur.sejours=actifs, ADR 0017) : les lits reçoivent des patients générés, qui sortent en
     * fin de traitement ; le SIH prévient le poste par sa propre liaison TLS (certificat SIH). Avec
     * simulateur.sejours=desactives, comportement d'avant : un patient fixe PAT-xxx par appareil (bancs de charge).
     */
    static HopitalSimule demarrerHopital(Configuration config, List<AppareilSimule> appareils,
                                         java.util.Map<TypeParametre, Duration> periodes,
                                         java.util.function.Function<String, SSLContext> contextes, String hote, int port,
                                         Duration reconnexion, double probabilite) {
        if (!config.choix("simulateur.sejours", "actifs", "desactives").equals("actifs")) return null;
        var reglages = new HopitalSimule.Reglages(
                config.decimal("simulateur.reanimation.partDesLits", 0, 1),
                config.entier("simulateur.reanimation.litsReserves", 0, 1_000),
                Long.parseLong(config.texte("simulateur.graine", "2027").strip()),
                config.decimal("simulateur.sejours.acceleration", 0.001, 1_000_000),
                config.decimal("simulateur.sejours.tauxOccupation", 0, 1),
                Duration.ofMinutes(config.entier("simulateur.sejours.menageMinMinutes", 60, 0, 10_000)),
                Duration.ofMinutes(config.entier("simulateur.sejours.menageMaxMinutes", 180, 0, 10_000)),
                config.decimal("simulateur.pannesParLitEtParJour", 0, 10_000),
                probabilite);
        HopitalSimule hopital = new HopitalSimule(reglages, appareils, periodes, java.time.Clock.systemUTC());
        LiaisonSih liaison = new LiaisonSih(contextes.apply("SIH").getSocketFactory(), hote, port, reconnexion,
                hopital::etatPourReconnexion);
        hopital.relierSih(liaison::envoyer);
        Thread.ofVirtual().name("liaison-sih").start(liaison);
        hopital.demarrer();
        laisserPasserLesAdmissions(liaison, appareils.size());
        JOURNAL.info(() -> String.format("Hôpital simulé : %d lits, occupés %s, durées de séjour accélérées x%s",
                appareils.size(), hopital.occupation(), reglages.acceleration()));
        return hopital;
    }

    /**
     * Comme à l'hôpital, le patient est admis avant que son moniteur soit branché. Les deux ont leur propre connexion :
     * sans cette pause, au lancement, une première mesure peut dépasser l'admission et être jugée avec les seuils par
     * défaut. Poste injoignable : les moniteurs démarrent quand même au bout de 5 s.
     */
    private static void laisserPasserLesAdmissions(LiaisonSih liaison, int lits) {
        try {
            for (int i = 0; i < 50 && !liaison.connectee(); i++) Thread.sleep(100);
            if (liaison.connectee()) Thread.sleep(Math.min(3000, 1000 + 10L * lits));   // le poste enregistre chaque admission en base
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Panneau de régie (simulateur.regie=active) : prise en main des patients simulés et scénarios.
     * Écoute sur simulateur.regie.adresse (127.0.0.1 par défaut), comptes administrateurs séparés des soignants.
     */
    static com.medmon.simulateur.regie.ServeurRegie demarrerRegie(Configuration config, List<AppareilSimule> appareils) {
        if (!config.choix("simulateur.regie", "active", "desactivee").equals("active")) return null;
        Path comptes = Path.of(config.texte("simulateur.regie.comptes", "config/admins.properties"));
        if (!config.estEnProduction()) {
            com.medmon.securite.Authentification.creerCompteSiAbsent(comptes, "admin").ifPresent(mdp -> System.out.printf(
                    "%nCompte administrateur de la régie créé dans %s :%n  identifiant : admin%n  mot de passe : %s%n%n",
                    comptes, mdp));
        }
        if (!Files.exists(comptes)) {
            throw new IllegalStateException("aucun compte administrateur pour la régie : "
                    + "java -cp ... com.medmon.securite.OutilCompte <identifiant> " + comptes);
        }
        var auth = com.medmon.securite.Authentification.depuisFichier(comptes, Duration.ofHours(12));
        SSLContext tls = com.medmon.reception.ContexteTls.serveur(Path.of(config.texte("tls.keystore")),
                config.texte("tls.keystore.motdepasse").toCharArray());
        String adresse = config.texte("simulateur.regie.adresse", "127.0.0.1");
        int port = config.entier("simulateur.regie.port", 8444, 0, 65535);
        String dossier = config.texte("simulateur.regie.scenarios", "scenarios");
        var regie = new com.medmon.simulateur.regie.ServeurRegie(new java.net.InetSocketAddress(adresse, port), tls, appareils,
                new com.medmon.simulateur.regie.CatalogueScenarios(dossier.isBlank() ? null : Path.of(dossier)),
                new com.medmon.simulateur.regie.JournalRegie(), auth);
        regie.definirSeuils(config.seuils());
        regie.demarrer();
        System.out.printf("Régie de la simulation : https://%s:%d/ (comptes : %s)%n",
                adresse.equals("0.0.0.0") || adresse.equals("127.0.0.1") ? "localhost" : adresse, regie.port(), comptes);
        return regie;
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

    /**
     * Générateurs d'un patient pour les paramètres demandés (la diastolique suit la systolique). Chaque générateur
     * est enveloppé dans un {@link GenerateurPilote} : le panneau de régie peut le prendre en main à tout moment.
     */
    static List<AppareilSimule.Voie> voies(java.util.Map<TypeParametre, Duration> periodes, Random graine, double probabilite) {
        List<AppareilSimule.Voie> voies = new ArrayList<>();
        GenerateurPilote systolique = null;
        for (var e : periodes.entrySet()) {
            Random r = new Random(graine.nextLong());
            GenerateurParametre g = switch (e.getKey()) {
                case FREQUENCE_CARDIAQUE -> new GenerateurFrequenceCardiaque(r, probabilite);
                case SATURATION_OXYGENE -> new GenerateurVital(GenerateurVital.SATURATION, r, probabilite);
                case PRESSION_SYSTOLIQUE -> new GenerateurVital(GenerateurVital.SYSTOLIQUE, r, probabilite);
                case PRESSION_DIASTOLIQUE -> {
                    GenerateurPilote pas = systolique;   // la diastolique suit la systolique envoyée (pilotée ou non)
                    yield new GenerateurDiastolique(pas::derniere, pas::etat, r);
                }
                case FREQUENCE_RESPIRATOIRE -> new GenerateurVital(GenerateurVital.RESPIRATION, r, probabilite);
                case TEMPERATURE -> new GenerateurVital(GenerateurVital.TEMPERATURE, r, probabilite);
            };
            GenerateurPilote pilote = new GenerateurPilote(g, new Random(graine.nextLong()));
            if (e.getKey() == TypeParametre.PRESSION_SYSTOLIQUE) systolique = pilote;
            voies.add(new AppareilSimule.Voie(pilote, e.getValue()));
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
