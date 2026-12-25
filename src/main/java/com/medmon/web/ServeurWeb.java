package com.medmon.web;

import com.medmon.admissions.RegistreSejours;
import com.medmon.interop.ServiceInterop;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.moniteurs.Moniteurs;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.SejourRepository;
import com.medmon.persistance.TraceRepository;
import com.medmon.reception.ContexteTls;
import com.medmon.reception.RegistreRevocations;
import com.medmon.reception.ServeurReception;
import com.medmon.reception.SuiviSequences;
import com.medmon.securite.Authentification;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Serveur HTTPS du tableau de bord (com.sun.net.httpserver, inclus dans le JDK) : ouvre le port, installe les routes et
 * reçoit du poste ce qu'elles doivent lire (méthodes {@code definir...}). Une requête suit toujours le même chemin :
 * <pre>
 *   ServeurWeb  →  Acces (session, droit du rôle)  →  Routes... (une classe par sujet)  →  Http (réponse)
 * </pre>
 * <ul>
 *   <li>{@link RoutesFlux} : mesures, alertes et courbes en direct</li>
 *   <li>{@link RoutesMesures}, {@link RoutesAlertes}, {@link RoutesSejours}, {@link RoutesSeuils} : données du tableau de bord</li>
 *   <li>{@link RoutesExport} : PDF, FHIR et HL7</li>
 *   <li>{@link RoutesSession} : connexion, compte, audit, santé ; {@link RoutesAdmin} : comptes et appareils</li>
 *   <li>{@link RoutesLits} : moniteurs et lits occupés ; {@link PagesStatiques} : pages, styles et scripts</li>
 * </ul>
 * Une requête = un thread virtuel : les connexions SSE, qui restent ouvertes, ne coûtent presque rien.
 */
public final class ServeurWeb implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ServeurWeb.class.getName());

    static {
        ExecuteurWeb.preparerServeurHttp();
        // Nagle désactivé par défaut (D-16) : sans cela chaque petite réponse attend jusqu'à 40 ms l'accusé de
        // réception différé du client. Mesuré par PerformanceChargementTest : 1 200 petites requêtes passaient
        // de 10,8 s à ≈ 1 s. PosteSurveillance peut l'avoir réglé avant (web.tcpNoDelay) ; on ne l'écrase pas.
        if (System.getProperty("sun.net.httpserver.nodelay") == null) System.setProperty("sun.net.httpserver.nodelay", "true");
    }

    private final HttpsServer serveur;
    private final ExecutorService executeur;
    private final Acces acces = new Acces();
    private final SourcesWeb sources;
    private final RoutesFlux flux;
    private volatile boolean demarre;

    public ServeurWeb(int port, SSLContext contexte, MesureRepository mesures, AlerteRepository alertes) {
        this(port, contexte, mesures, alertes, new DiffuseurSse());
    }

    public ServeurWeb(int port, SSLContext contexte, MesureRepository mesures, AlerteRepository alertes,
                      DiffuseurSse diffuseur) {
        sources = new SourcesWeb(mesures, alertes, diffuseur);
        try {
            serveur = HttpsServer.create(new InetSocketAddress(port), 0);
        } catch (IOException e) {
            throw new IllegalStateException("impossible d'ouvrir le port HTTPS " + port, e);
        }
        serveur.setHttpsConfigurator(new HttpsConfigurator(Objects.requireNonNull(contexte, "contexte")) {
            @Override
            public void configure(HttpsParameters parametres) {
                SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
                ssl.setProtocols(ContexteTls.PROTOCOLES);   // TLS 1.3 et 1.2 seulement
                parametres.setSSLParameters(ssl);
            }
        });
        executeur = ExecuteurWeb.creer("web");
        serveur.setExecutor(executeur);
        flux = new RoutesFlux(acces, sources);
        flux.installer(serveur);
        new RoutesMesures(acces, sources).installer(serveur);
        new RoutesAlertes(acces, sources).installer(serveur);
        new RoutesSejours(acces, sources).installer(serveur);
        new RoutesSeuils(acces, sources).installer(serveur);
        new RoutesExport(acces, sources).installer(serveur);
        new RoutesSession(acces, sources).installer(serveur);
        new PagesStatiques(acces).installer(serveur);
    }

    // ---------------------------------------------------------------- accès

    /**
     * Exige la connexion d'un soignant pour tout le tableau de bord et ses données (à appeler avant
     * {@link #demarrer()}). Sans appel, le tableau de bord est ouvert (démonstration, tests).
     */
    public void exigerConnexion(Authentification authentification) {
        acces.exigerConnexion(authentification);
    }

    /** Mandataires inverses (Caddy...) dont on croit l'en-tête X-Forwarded-For : voir {@link Acces#adresseClient}. */
    public void definirProxysDeConfiance(Set<String> adresses) {
        acces.definirProxysDeConfiance(adresses);
    }

    /** Branche les acquittements partagés et le journal d'audit (à appeler avant {@link #demarrer()}). */
    public void definirTraces(TraceRepository traces) {
        acces.definirTraces(traces);
    }

    /** Coupe les flux temps réel dont la session n'est plus valable : voir {@link RoutesFlux#verifierSessions}. */
    public void verifierSessions() {
        flux.verifierSessions();
    }

    // ---------------------------------------------------------------- routes facultatives

    /** Page d'administration : comptes et appareils (ADR 0019, ADR 0020). À appeler après {@link #exigerConnexion}. */
    public void activerAdministration(ServeurReception reception, RegistreRevocations revocations) {
        new RoutesAdmin(acces, reception, revocations, flux::verifierSessions).installer(serveur);
    }

    /** Moniteurs et lits occupés (ADR 0030, ADR 0031). */
    public void activerLits(RegistreSejours registre, Moniteurs moniteurs) {
        new RoutesLits(acces, registre, moniteurs).installer(serveur);
    }

    // ---------------------------------------------------------------- sources lues par les routes

    /** Source du JSON renvoyé par /api/sante (compteurs de fonctionnement, pour la supervision et les bancs). */
    public void definirEtatSante(Supplier<String> source) {
        sources.etatSante = Objects.requireNonNull(source, "source");
    }

    /** Branche la source des seuils affichés par le tableau de bord (ex. {@code moteur::seuils}). */
    public void definirSeuils(Supplier<Map<TypeParametre, Seuil>> source) {
        sources.seuils = Objects.requireNonNull(source, "source");
    }

    /** Alertes affichées avant leur écriture en base (ADR 0033) : ajoutées, sans id, à ce que la base répond. */
    public void definirAlertesNonEnregistrees(Supplier<List<Alerte>> source) {
        sources.alertesNonEnregistrees = Objects.requireNonNull(source, "source");
    }

    /**
     * Branche l'escalade des alertes sans réponse (ADR 0023).
     *
     * @param enCours         JSON des alertes escaladées, pour un écran qui se connecte
     * @param surAcquittement prévenu de chaque acquittement accepté : l'alerte n'escalade plus
     */
    public void definirEscalade(Supplier<String> enCours, LongConsumer surAcquittement) {
        sources.escalades = Objects.requireNonNull(enCours, "enCours");
        sources.surAcquittement = Objects.requireNonNull(surAcquittement, "surAcquittement");
    }

    /** Branche l'export FHIR et HL7 v2 (ADR 0024). Sans appel, ces routes répondent 404. */
    public void definirInterop(ServiceInterop service) {
        sources.interop = Objects.requireNonNull(service, "service");
    }

    /** Branche les courbes ECG et pouls en direct. Sans appel, la route répond 404 et la page n'affiche pas de tracé. */
    public void definirOndes(FluxOndes flux) {
        sources.fluxOndes = Objects.requireNonNull(flux, "flux");
    }

    /** Mesures perdues par moniteur, pour {@code /api/liaison}. */
    public void definirSequences(SuiviSequences sequences) {
        sources.sequences = Objects.requireNonNull(sequences, "sequences");
    }

    /** Branche les séjours en cours : liste, seuils réglés à la main et seuils effectifs d'un séjour. */
    public void definirRegistre(RegistreSejours registre) {
        sources.registre = Objects.requireNonNull(registre, "registre");
        definirSejours(registre::json);
    }

    /** Source du JSON des séjours en cours (identité, pathologie, seuils du patient), ex. {@code registre::json}. */
    public void definirSejours(Supplier<String> source) {
        sources.sejours = Objects.requireNonNull(source, "source");
    }

    /** Séjours enregistrés en base : terminés et leur bilan (ADR 0018). */
    public void definirDepotSejours(SejourRepository depot) {
        sources.depotSejours = Objects.requireNonNull(depot, "depot");
    }

    /** Lectures d'historique en base simultanées : voir {@link SourcesWeb#lireEnBase}. */
    public void definirLecturesBaseMax(int max) {
        sources.lecturesBase = new Semaphore(max);
    }

    /** Courbes récentes en mémoire pour {@code /api/recentes} (alimentées par le diffuseur). */
    public void definirFenetre(FenetreRecente fenetre) {
        sources.fenetre = fenetre;
        sources.diffuseur.definirFenetre(fenetre);
    }

    /** Source des dernières mesures de chaque patient et paramètre (ex. {@code pipeline::dernieresMesures}). */
    public void definirDernieres(Supplier<List<Mesure>> source) {
        sources.dernieres = Objects.requireNonNull(source, "source");
    }

    /** Diffuseur SSE à brancher sur le pipeline de traitement. */
    public DiffuseurSse diffuseur() {
        return sources.diffuseur;
    }

    // ---------------------------------------------------------------- cycle de vie

    public void demarrer() {
        serveur.start();
        demarre = true;
        LOG.info(() -> "tableau de bord disponible sur https://localhost:" + port() + "/");
    }

    /** Port réellement écouté (utile avec le port 0). */
    public int port() {
        return serveur.getAddress().getPort();
    }

    @Override
    public void close() {
        if (sources.fluxOndes != null) sources.fluxOndes.close();
        sources.diffuseur.close();          // libère d'abord les requêtes SSE en attente
        if (demarre) serveur.stop(0);
        executeur.shutdownNow();
    }

    /** Charge un SSLContext serveur depuis un keystore PKCS12 (délègue à {@link ContexteTls}). */
    public static SSLContext chargerContexteSsl(Path keystore, char[] motDePasse) {
        return ContexteTls.serveur(keystore, motDePasse);
    }
}
