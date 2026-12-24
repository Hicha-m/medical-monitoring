package com.medmon.app;

import com.medmon.config.Configuration;
import com.medmon.modele.Alerte;
import com.medmon.persistance.EcrivainParLots;
import com.medmon.persistance.FabriqueRepositories;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.Persistance;
import com.medmon.reception.ContexteTls;
import com.medmon.reception.ServeurReception;
import com.medmon.securite.Authentification;
import com.medmon.traitement.MoteurAlertes;
import com.medmon.traitement.PipelineTraitement;
import com.medmon.web.DiffuseurSse;
import com.medmon.web.ServeurWeb;

import javax.net.ssl.SSLContext;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Le programme du poste de surveillance, assemblé à partir de la configuration :
 * persistance, moteur d'alertes, pipeline, serveur web (HTTPS + SSE) et réception TLS des appareils.
 * Utilisé par {@link Application} et par les bancs d'essai (même code, mêmes réglages).
 */
public final class PosteSurveillance implements AutoCloseable {
    /** Au-delà, une alerte qui attend la base est signalée par /api/sante (quelques millisecondes en temps normal). */
    private static final java.time.Duration RETARD_ECRITURE_ALERTES = java.time.Duration.ofSeconds(2);
    private final Configuration config;
    private final FabriqueRepositories repositories;
    private final MesureRepository ecritureMesures;
    private final ServeurWeb web;
    private final DiffuseurSse diffuseur;
    private final ServeurReception reception;
    private final com.medmon.web.FluxOndes ondes;
    private final PipelineTraitement pipeline;
    private final com.medmon.admissions.RegistreSejours registre;
    /** Relance puis appel du médecin quand personne n'acquitte (ADR 0023). */
    private final com.medmon.traitement.Escalade escalade;
    /** Vérifie chaque seconde qu'aucun appareil n'est devenu muet (alerte SIGNAL_PERDU). */
    private final ScheduledExecutorService veilleSignaux = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("veille-signaux").daemon(true).factory());
    /** Écrit les alertes en base après leur affichage (ADR 0033). Un seul thread : elles restent dans l'ordre. */
    private final java.util.concurrent.ExecutorService ecrivainAlertes = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("ecrivain-alertes").daemon(true).factory());
    private final Instant demarrage = Instant.now();
    private final com.medmon.reception.RegistreRevocations revocations;
    /** Ce qui ne va pas, pour /api/sante et la supervision externe. */
    private final Diagnostic diagnostic;
    private final ScheduledExecutorService tacheDiagnostic = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("diagnostic").daemon(true).factory());
    /** Résumé par minute puis purge des mesures anciennes (null si conservation.active=false). */
    private final com.medmon.persistance.Conservation conservation;
    /** Bilan de chaque séjour terminé (ADR 0018). */
    private final com.medmon.persistance.BilansSejours bilans;
    private final ScheduledExecutorService tacheConservation = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("conservation").daemon(true).factory());

    public PosteSurveillance(Configuration config) throws Exception {
        this.config = config.verifiee();

        repositories = Persistance.creer(config);
        repositories.initialiserSchema();
        ecritureMesures = Persistance.ecritureMesures(config, repositories);

        boolean tlsMutuel = config.texte("reception.certificatClient").equals("obligatoire");
        SSLContext tls = tlsMutuel
                ? ContexteTls.serveur(Path.of(config.texte("tls.keystore")), config.texte("tls.keystore.motdepasse").toCharArray(),
                        Path.of(config.texte("tls.truststore")), config.texte("tls.truststore.motdepasse").toCharArray())
                : ContexteTls.serveur(Path.of(config.texte("tls.keystore")), config.texte("tls.keystore.motdepasse").toCharArray());

        // Flux SSE : beaucoup de petits événements sur une même connexion. Avec l'algorithme de Nagle, un événement
        // attend l'accusé de réception du précédent, que le navigateur retarde jusqu'à 40 ms (ACK différé) :
        // c'était la latence maximale mesurée (≈ 45 ms). Lu par le serveur HTTP du JDK à sa première création.
        if (System.getProperty("sun.net.httpserver.nodelay") == null) {
            System.setProperty("sun.net.httpserver.nodelay", Boolean.toString(config.booleen("web.tcpNoDelay", true)));
        }
        diffuseur = new DiffuseurSse(config.entier("sse.capaciteFileClient", 0, 1_000_000),
                config.entier("sse.pingSecondes", 1, 3600), config.entier("sse.clientsMax", 1, 10_000));
        web = new ServeurWeb(config.entier("web.port", 0, 65535), tls,
                repositories.mesures(), repositories.alertes(), diffuseur);

        MoteurAlertes moteur = new MoteurAlertes(config.seuils(), config.reglesAlerte());
        // Reprise après redémarrage : les alertes encore ouvertes en base redeviennent suivies.
        for (Alerte doublon : moteur.restaurer(repositories.alertes().actives())) {
            repositories.alertes().fermer(doublon.fermee(Instant.now()));
        }
        web.definirSeuils(moteur::seuils);
        pipeline = new PipelineTraitement(moteur, ecritureMesures, repositories.alertes(), diffuseur, ecrivainAlertes);
        web.definirAlertesNonEnregistrees(pipeline::alertesNonEnregistrees);

        reception = new ServeurReception(config.entier("reception.port", 0, 65535), tls, pipeline,
                new ServeurReception.Reglages(
                        config.entier("reception.tailleMaxLigne", 64, 1_000_000),
                        config.entier("reception.connexionsMax", 1, 1_000_000),
                        config.entier("reception.delaiInactiviteMs", 0, 3_600_000),
                        config.choix("reception.threads", "virtuels", "systeme").equals("virtuels")));
        reception.appliquerControles(new com.medmon.reception.ControlesMesures(
                config.entier("reception.avanceMaxMs", 0, 3_600_000),
                config.entier("reception.retardMaxMs", 0, 86_400_000),
                config.entier("reception.mesuresMaxParSeconde", 0, 1_000_000),
                config.booleen("reception.verrouillerPatient", true),
                listeTexte(config.texte("reception.appareilsRevoques", ""))));
        // Séjours (ADR 0017) : admissions et sorties envoyées par le SIH sur le port de réception.
        registre = new com.medmon.admissions.RegistreSejours(repositories.sejours(), repositories.reglagesSeuils(), moteur, pipeline,
                reception.attaches(), repositories.traces(), java.time.Clock.systemUTC());
        registre.definirPublication(diffuseur::publier);
        registre.charger();
        pipeline.definirSignalAttendu(registre::signalAttendu);
        reception.accepterAdmissions(registre, listeTexte(config.texte("reception.sourcesAdmission", "SIH")));
        web.definirRegistre(registre);
        web.definirSequences(reception.sequences());
        web.activerLits(registre, new com.medmon.moniteurs.Moniteurs(registre, reception, moteur, java.time.Clock.systemUTC()));
        web.definirDepotSejours(repositories.sejours());
        if (tlsMutuel) reception.exigerCertificatClient(config.booleen("reception.verifierIdentiteAppareil", true));
        revocations = new com.medmon.reception.RegistreRevocations(repositories.revocations());
        reception.definirRevocations(revocations);
        if (config.texte("web.connexion").equals("obligatoire")) {
            web.exigerConnexion(authentification(config));
            web.activerAdministration(reception, revocations);
        }
        diagnostic = new Diagnostic(repositories::joignable, reception::connexionsActives,
                () -> pipeline.ecritureEnRetard(RETARD_ECRITURE_ALERTES) ? pipeline.alertesEnAttenteBase() : 0,
                () -> ecritureMesures instanceof EcrivainParLots e ? e.enAttente() : 0,
                config.entier("db.lots.capaciteFile", 300_000, 1, 10_000_000) / 2,
                ContexteTls.expiration(Path.of(config.texte("tls.keystore")), config.texte("tls.keystore.motdepasse").toCharArray()),
                config.texte("sauvegarde.etat", "").isBlank() ? null : Path.of(config.texte("sauvegarde.etat")),
                java.time.Duration.ofHours(config.entier("sauvegarde.ageMaxHeures", 26, 1, 8760)),
                java.time.Clock.systemUTC());
        web.definirProxysDeConfiance(listeTexte(config.texte("web.proxysDeConfiance", "")));
        web.definirEtatSante(this::etatJson);
        web.definirTraces(repositories.traces());
        escalade = new com.medmon.traitement.Escalade(
                config.delaisEscalade(com.medmon.modele.Gravite.CRITIQUE),
                config.delaisEscalade(com.medmon.modele.Gravite.AVERTISSEMENT),
                moteur::alertesActives, this::publierEscalade);
        escalade.reprendre(moteur.alertesActives(), repositories.traces().acquittementsActifs().keySet());
        web.definirEscalade(() -> com.medmon.web.Json.tableau(escalade.enCours(), com.medmon.web.Json::escalade),
                escalade::acquitter);
        if (config.booleen("interop.active", true)) {
            web.definirInterop(new com.medmon.interop.ServiceInterop(registre::enCours, registre::sejourDe,
                    s -> moteur.seuilsPour(s.patient().ipp()), repositories.mesures(), pipeline::dernieresMesures,
                    java.time.Clock.systemUTC()));
        }
        ondes = new com.medmon.web.FluxOndes(config.entier("sse.pingSecondes", 1, 3600), config.entier("sse.clientsMax", 1, 10_000));
        reception.definirOndes(ondes::recevoir);
        web.definirOndes(ondes);
        web.definirDernieres(pipeline::dernieresMesures);
        int pool = config.entier("db.pool.taille", 8, 1, 1000);
        web.definirLecturesBaseMax(Math.max(1, Math.min(config.entier("web.lecturesBaseMax", 4, 1, 1000), pool - 2)));
        web.definirFenetre(new com.medmon.web.FenetreRecente(
                java.time.Duration.ofSeconds(config.entier("web.fenetreRecenteSecondes", 120, 60, 3600))));
        bilans = new com.medmon.persistance.BilansSejours(repositories.mesures(), repositories.sejours(),
                java.time.Clock.systemUTC());
        conservation = config.booleen("conservation.active", true)
                ? new com.medmon.persistance.Conservation(repositories.mesures(), config.reglesConservation(),
                        java.time.Clock.systemUTC())
                : null;
    }

    /** Tous les écrans d'abord, puis le journal d'audit : une base en panne ne retarde pas l'appel. */
    private void publierEscalade(com.medmon.traitement.Escalade.Evenement e) {
        diffuseur.publier("escalade", com.medmon.web.Json.escalade(e));
        try {
            repositories.traces().noter(new com.medmon.modele.EntreeAudit(e.a(), "système", "ESCALADE",
                    "alerte " + (e.alerte().id() == null ? "non enregistrée" : e.alerte().id()) + ", chambre "
                            + e.alerte().chambre() + " : "
                            + (e.niveau() == com.medmon.traitement.Escalade.MEDECIN ? "appel du médecin" : "rappel"), null));
        } catch (RuntimeException ex) {
            System.getLogger(PosteSurveillance.class.getName())
                    .log(System.Logger.Level.ERROR, "escalade non notée au journal d'audit", ex);
        }
    }

    private static java.util.Set<String> listeTexte(String valeur) {
        java.util.Set<String> r = new java.util.HashSet<>();
        for (String s : valeur.split(",")) if (!s.isBlank()) r.add(s.strip());
        return r;
    }

    /**
     * Comptes du poste. En développement, crée un compte par rôle si le fichier n'existe pas. Dans tous les modes, crée
     * un administrateur s'il n'y en a aucun (installation d'avant les rôles) : sinon personne ne pourrait gérer les comptes.
     */
    private static Authentification authentification(Configuration config) {
        Path fichier = Path.of(config.texte("web.comptes"));
        if (!config.estEnProduction()) {
            annoncerSiCree(fichier, "infirmier", com.medmon.securite.Role.INFIRMIER);
            annoncerSiCree(fichier, "medecin", com.medmon.securite.Role.MEDECIN);
        }
        if (!java.nio.file.Files.exists(fichier)) {
            throw new IllegalStateException("aucun compte soignant : créez-en un avec "
                    + "java -cp ... com.medmon.securite.OutilCompte <identifiant> " + fichier);
        }
        annoncerSiCree(fichier, "admin", com.medmon.securite.Role.ADMIN);
        return Authentification.depuisFichier(fichier, java.time.Duration.ofHours(config.entier("web.sessionHeures", 1, 168)));
    }

    private static void annoncerSiCree(Path fichier, String identifiant, com.medmon.securite.Role role) {
        Authentification.garantirRole(fichier, identifiant, role).ifPresent(c -> System.out.printf(
                "%nCompte %s créé dans %s :%n  identifiant : %s%n  mot de passe : %s%n",
                role.libelle().toLowerCase(Locale.ROOT), fichier, c.getKey(), c.getValue()));
    }

    public void demarrer() throws Exception {
        diagnostic.executer();
        tacheDiagnostic.scheduleWithFixedDelay(diagnostic::executer, 10, 10, TimeUnit.SECONDS);
        web.demarrer();
        reception.demarrer();
        veilleSignaux.scheduleAtFixedRate(() -> {
            try {
                pipeline.verifierSignaux(Instant.now());
                escalade.verifier(Instant.now());
                pipeline.demanderEcriture();
                web.verifierSessions();
            } catch (RuntimeException e) {
                System.getLogger(PosteSurveillance.class.getName())
                        .log(System.Logger.Level.ERROR, "vérification des signaux impossible", e);
            }
        }, 1, 1, TimeUnit.SECONDS);
        if (conservation != null) {
            // Thread séparé : une purge longue (premier démarrage sur une grosse base) ne retarde pas la veille.
            int intervalle = config.entier("conservation.intervalleSecondes", 60, 1, 86_400);
            tacheConservation.scheduleWithFixedDelay(() -> {
                try {
                    conservation.executerUnTour();
                    bilans.executerUnTour();
                } catch (RuntimeException e) {
                    System.getLogger(PosteSurveillance.class.getName())
                            .log(System.Logger.Level.ERROR, "conservation des mesures : tour en échec", e);
                }
            }, 30, intervalle, TimeUnit.SECONDS);
        }
    }

    public com.medmon.persistance.Conservation conservation() { return conservation; }

    public com.medmon.admissions.RegistreSejours registre() { return registre; }

    public int portWeb() { return web.port(); }

    public int portReception() { return reception.port(); }

    public ServeurReception reception() { return reception; }

    public DiffuseurSse diffuseur() { return diffuseur; }

    public MesureRepository ecritureMesures() { return ecritureMesures; }

    public FabriqueRepositories repositories() { return repositories; }

    /** Compteurs de fonctionnement, servis sur /api/sante. */
    public String etatJson() {
        Runtime rt = Runtime.getRuntime();
        StringBuilder sb = new StringBuilder("{");
        sb.append(diagnostic.json()).append(',');
        champ(sb, "depuisSecondes", Instant.now().getEpochSecond() - demarrage.getEpochSecond());
        champ(sb, "appareilsConnectes", reception.connexionsActives());
        champ(sb, "mesuresRecues", reception.mesuresRecues());
        champ(sb, "lignesRejetees", reception.lignesRejetees());
        champ(sb, "usurpationsRefusees", reception.usurpationsRefusees());
        champ(sb, "connexionsRefusees", reception.connexionsRefusees());
        champ(sb, "mesuresInvraisemblables", reception.mesuresInvraisemblables());
        champ(sb, "mesuresLimitees", reception.mesuresLimitees());
        champ(sb, "incoherencesPatient", reception.incoherencesPatient());
        champ(sb, "mesuresPerdues", reception.sequences().totalPerdues());
        champ(sb, "mesuresTardives", pipeline.mesuresTardives());
        champ(sb, "doublonsIgnores", pipeline.doublons());
        champ(sb, "appareilsRevoquesRefuses", reception.appareilsRevoquesRefuses());
        champ(sb, "deconnexionsInactivite", reception.deconnexionsInactivite());
        champ(sb, "alertesEnAttenteBase", pipeline.alertesEnAttenteBase());
        champ(sb, "alertesEscaladees", escalade.enCours().size());
        champ(sb, "sejoursEnCours", registre.enCours().size());
        champ(sb, "admissionsRefusees", registre.enAttenteDeLit().size());
        champ(sb, "messagesSih", reception.messagesSih());
        champ(sb, "messagesSihRefuses", reception.messagesSihRefuses());
        champ(sb, "ondesRecues", ondes.recues());
        champ(sb, "ondesRefusees", reception.ondesRefusees());
        champ(sb, "ecransOndes", ondes.ecrans());
        champ(sb, "navigateursConnectes", diffuseur.nombreClients());
        champ(sb, "navigateursTropLents", diffuseur.clientsTropLents());
        if (ecritureMesures instanceof EcrivainParLots e) {
            champ(sb, "mesuresEnAttenteEcriture", e.enAttente());
            champ(sb, "mesuresEcrites", e.ecrites());
            champ(sb, "mesuresAbandonnees", e.abandonnees());
            champ(sb, "echecsEcriture", e.echecs());
            sb.append("\"dureeDernierLotMs\":").append(String.format(Locale.ROOT, "%.2f", e.dureeDernierLotMs())).append(',');
        }
        if (conservation != null) {
            champ(sb, "agregatsMinuteCrees", conservation.totalAgregats());
            champ(sb, "mesuresPurgees", conservation.totalMesuresSupprimees());
            champ(sb, "agregatsPurges", conservation.totalAgregatsSupprimes());
            champ(sb, "agregatsHeureCrees", conservation.totalAgregatsHeure());
            champ(sb, "agregatsHeurePurges", conservation.totalAgregatsHeureSupprimes());
            champ(sb, "echecsConservation", conservation.echecs());
            champ(sb, "contextesAlertesGardes", conservation.totalContextes());
            champ(sb, "blocsPatientsPartisSupprimes", conservation.totalPartisSupprimes());
            champ(sb, "bilansSejourCalcules", bilans.calcules());
            var volumes = conservation.derniersVolumes();
            if (volumes != null) {
                // Place estimée (lignes × octets mesurés) face aux budgets ; taille réelle des fichiers à part.
                champ(sb, "octetsMesuresBrutes", volumes.brutes());
                champ(sb, "octetsResumesMinute", volumes.minutes());
                champ(sb, "octetsResumesHeure", volumes.heures());
                champ(sb, "octetsSurDisque", volumes.disque());
                champ(sb, "limiteBrutes", conservation.regles().limiteBrutes());
                champ(sb, "limiteTotale", conservation.regles().limiteTotale());
            }
            var bilan = conservation.dernierBilan();
            if (bilan != null) champ(sb, "dureeDernierTourConservationMs", bilan.duree().toMillis());
        }
        champ(sb, "memoireUtiliseeMo", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
        champ(sb, "memoireMaxMo", rt.maxMemory() / (1024 * 1024));
        champ(sb, "threadsSysteme", ManagementFactory.getThreadMXBean().getThreadCount());
        sb.append("\"chargeCpuProcessus\":").append(String.format(Locale.ROOT, "%.3f", cpuProcessus()));
        return sb.append('}').toString();
    }

    private static void champ(StringBuilder sb, String nom, long valeur) {
        sb.append('"').append(nom).append("\":").append(valeur).append(',');
    }

    /** Part du CPU de la machine utilisée par ce processus (0..1), ou -1 si inconnue. */
    static double cpuProcessus() {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            return os.getProcessCpuLoad();
        }
        return -1;
    }

    @Override
    public void close() {
        veilleSignaux.shutdownNow();
        tacheConservation.shutdownNow();
        tacheDiagnostic.shutdownNow();
        reception.close();
        web.close();
        ecrivainAlertes.shutdown();
        try {
            if (ecrivainAlertes.awaitTermination(10, TimeUnit.SECONDS)) pipeline.ecrireAlertes();   // ce qui reste
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (pipeline.alertesEnAttenteBase() > 0) {
            System.getLogger(PosteSurveillance.class.getName()).log(System.Logger.Level.ERROR,
                    "arrêt : " + pipeline.alertesEnAttenteBase() + " écritures d'alertes non faites (base injoignable)");
        }
        if (ecritureMesures instanceof EcrivainParLots e) e.close();
        repositories.close();
    }
}
