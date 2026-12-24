package com.medmon.web;

import com.medmon.modele.TypeParametre;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.medmon.reception.ContexteTls;
import com.medmon.securite.Authentification;
import com.medmon.securite.Droit;
import com.medmon.securite.Role;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Serveur HTTPS du tableau de bord (com.sun.net.httpserver, inclus dans le JDK).
 * <ul>
 *   <li>{@code GET /} et fichiers statiques du classpath {@code /web/}</li>
 *   <li>{@code GET /events} : flux SSE (mesures et alertes)</li>
 *   <li>{@code GET /api/ondes?patient=...} : courbes ECG et pouls d'un patient en direct (SSE, ADR 0035)</li>
 *   <li>{@code GET /api/alertes/actives} : alertes en cours (JSON)</li>
 *   <li>{@code GET /api/historique?patient=PAT-001&type=FREQUENCE_CARDIAQUE&minutes=10} : mesures (JSON)</li>
 *   <li>{@code GET /api/tendance?patient=PAT-001&type=SATURATION_OXYGENE&heures=48} : résumés par minute
 *       (min, max, moyenne), disponibles après la purge des mesures brutes (ADR 0014) ; {@code pas=15} les
 *       regroupe par 15 minutes</li>
 *   <li>{@code POST /api/seuils/patient} : règle les seuils d'un patient, ou revient à ceux de sa pathologie (ADR 0025)</li>
 *   <li>{@code GET /api/seuils/service} : seuils de tout le service ; {@code /effet} : patients qu'un changement
 *       toucherait ; {@code POST .../regler} : les règle (ADR 0027)</li>
 *   <li>{@code GET /api/escalades} : alertes restées sans réponse (ADR 0023)</li>
 *   <li>{@code GET /api/export/bilan?sejour=ID} : bilan du séjour en PDF, réservé au médecin (ADR 0036)</li>
 *   <li>{@code GET /fhir/...} et {@code GET /hl7/oru?patient=...} : export aux formats standard (ADR 0024)</li>
 * </ul>
 * Une requête = un thread virtuel : les connexions SSE, qui restent ouvertes, ne coûtent presque rien.
 */
public final class ServeurWeb implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ServeurWeb.class.getName());
    private static final String RACINE_STATIQUE = "/web/";
    private static final int MINUTES_MAX = 24 * 60;
    /** Chemins statiques autorisés : segments simples, sans "..", sans antislash ni caractères exotiques. */
    private static final Pattern CHEMIN_SUR = Pattern.compile("(?:[A-Za-z0-9_-][A-Za-z0-9._-]*/)*[A-Za-z0-9_-][A-Za-z0-9._-]*");
    private static final Map<String, String> TYPES_CONTENU = Map.of(
            "html", "text/html; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "js", "text/javascript; charset=utf-8",
            "json", "application/json; charset=utf-8",
            "svg", "image/svg+xml",
            "png", "image/png",
            "ico", "image/x-icon",
            "woff2", "font/woff2",
            "txt", "text/plain; charset=utf-8");

    static {
        ExecuteurWeb.preparerServeurHttp();
        // Nagle désactivé par défaut (D-16) : sans cela chaque petite réponse attend jusqu'à 40 ms l'accusé de
        // réception différé du client. Mesuré par PerformanceChargementTest : 1 200 petites requêtes passaient
        // de 10,8 s à ≈ 1 s. PosteSurveillance peut l'avoir réglé avant (web.tcpNoDelay) ; on ne l'écrase pas.
        if (System.getProperty("sun.net.httpserver.nodelay") == null) System.setProperty("sun.net.httpserver.nodelay", "true");
    }

    private final HttpsServer serveur;
    private final ExecutorService executeur;
    private final DiffuseurSse diffuseur;
    private volatile java.util.function.Supplier<String> etatSante = () -> "{}";
    private final MesureRepository mesures;
    private final AlerteRepository alertes;
    private volatile boolean demarre;
    private volatile Authentification authentification;
    /** Adresses des mandataires inverses (Caddy...) dont on croit l'en-tête X-Forwarded-For. Vide = aucun. */
    private volatile java.util.Set<String> proxysDeConfiance = java.util.Set.of();
    /** Acquittements et journal d'audit (null : acquittement serveur indisponible, ex. tests). */
    private volatile com.medmon.persistance.TraceRepository traces;
    private volatile java.util.function.Supplier<java.util.List<com.medmon.modele.Mesure>> dernieres = java.util.List::of;
    private volatile FenetreRecente fenetre;

    /**
     * Préfixe {@code __Host-} : le navigateur n'accepte ce cookie que s'il est Secure, posé par ce même hôte,
     * pour Path=/ et sans Domain. Un sous-domaine ou une page HTTP ne peut ni le lire ni l'écraser.
     */
    static final String COOKIE_SESSION = "__Host-medmon_session";
    /** Fichiers servis sans connexion : la page de connexion et ce dont elle a besoin. */
    private static final java.util.Set<String> FICHIERS_PUBLICS = java.util.Set.of(
            "/connexion.html", "/connexion.css", "/connexion.js", "/favicon.svg",
            "/polices/ibm-plex-sans-latin-400-normal.woff2", "/polices/ibm-plex-sans-latin-600-normal.woff2");
    private static final int TAILLE_MAX_FORMULAIRE = 4096;
    /** Seuils courants, fournis par le moteur d'alertes (vide tant qu'aucun n'est branché). */
    private volatile java.util.function.Supplier<Map<TypeParametre, com.medmon.modele.Seuil>> seuils = Map::of;
    private volatile com.medmon.persistance.SejourRepository depotSejours;

    public ServeurWeb(int port, SSLContext contexte, MesureRepository mesures, AlerteRepository alertes) {
        this(port, contexte, mesures, alertes, new DiffuseurSse());
    }

    public ServeurWeb(int port, SSLContext contexte, MesureRepository mesures, AlerteRepository alertes,
                      DiffuseurSse diffuseur) {
        this.diffuseur = Objects.requireNonNull(diffuseur, "diffuseur");
        this.mesures = Objects.requireNonNull(mesures, "mesures");
        this.alertes = Objects.requireNonNull(alertes, "alertes");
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
        serveur.createContext("/events", protege(this::evenements));
        serveur.createContext("/api/ondes", protege(this::ondes));
        serveur.createContext("/api/alertes/actives", protege(this::alertesActives));
        serveur.createContext("/api/historique", protege(this::historique));
        serveur.createContext("/api/tendance", protege(this::tendance));
        serveur.createContext("/api/sante", publique(this::sante));   // compteurs seulement, aucune donnée patient
        serveur.createContext("/api/connexion", publique(this::connexion));
        serveur.createContext("/api/deconnexion", publique(this::deconnexion));
        serveur.createContext("/api/session", protege(null, this::session));
        serveur.createContext("/api/alertes/recentes", protege(this::alertesRecentes));
        serveur.createContext("/api/seuils", protege(this::seuilsCourants));
        serveur.createContext("/api/seuils/patient", protege(Droit.REGLER_SEUILS, this::reglerSeuil));
        serveur.createContext("/api/seuils/service", protege(this::seuilsService));
        serveur.createContext("/api/seuils/service/effet", protege(Droit.REGLER_SEUILS, this::effetSeuilService));
        serveur.createContext("/api/seuils/service/regler", protege(Droit.REGLER_SEUILS, this::reglerSeuilService));
        serveur.createContext("/api/alertes/acquitter", protege(Droit.ACQUITTER, this::acquitter));
        serveur.createContext("/api/acquittements", protege(this::acquittements));
        serveur.createContext("/api/audit", protege(Droit.ADMINISTRER, this::journalAudit));
        serveur.createContext("/api/dernieres", protege(this::dernieres));
        serveur.createContext("/api/recentes", protege(this::recentes));
        serveur.createContext("/api/sejours", protege(this::sejours));
        serveur.createContext("/api/sejours/termines", protege(this::sejoursTermines));
        serveur.createContext("/api/sejours/bilan", protege(this::bilanSejour));
        serveur.createContext("/api/sejours/mouvements", protege(this::mouvementsSejour));
        serveur.createContext("/api/liaison", protege(this::liaison));
        serveur.createContext("/api/alertes/contexte", protege(this::contexteAlerte));
        serveur.createContext("/api/escalades", protege(this::escalades));
        serveur.createContext("/api/export/bilan", protege(Droit.EXPORTER, this::exporterBilan));
        serveur.createContext("/fhir", protege(Droit.EXPORTER, this::fhir));
        serveur.createContext("/hl7/oru", protege(Droit.EXPORTER, this::hl7));
        serveur.createContext("/", protege(null, this::statique));   // pages et scripts : aucune donnée
    }

    /**
     * Exige la connexion d'un soignant pour tout le tableau de bord et ses données (à appeler avant
     * {@link #demarrer()}). Sans appel, le tableau de bord est ouvert (démonstration, tests).
     */
    /**
     * Derrière un mandataire inverse (HTTPS public avec Let's Encrypt), toutes les requêtes viennent de son adresse :
     * le blocage par adresse après des échecs de connexion bloquerait tout le monde, et l'audit ne verrait qu'une IP.
     * Pour ces seules adresses, l'adresse du client est lue dans X-Forwarded-For (dernière entrée, ajoutée par le
     * mandataire lui-même ; les précédentes peuvent être forgées par le client).
     */
    public void definirProxysDeConfiance(java.util.Set<String> adresses) {
        this.proxysDeConfiance = java.util.Set.copyOf(adresses);
    }

    String adresseClient(HttpExchange ex) {
        String directe = ex.getRemoteAddress().getAddress().getHostAddress();
        if (!proxysDeConfiance.contains(directe)) return directe;
        String transmise = ex.getRequestHeaders().getFirst("X-Forwarded-For");
        if (transmise == null || transmise.isBlank()) return directe;
        String derniere = transmise.substring(transmise.lastIndexOf(',') + 1).strip();
        return derniere.matches("[0-9A-Fa-f:.]{2,45}") ? derniere : directe;
    }

    public void exigerConnexion(Authentification authentification) {
        this.authentification = Objects.requireNonNull(authentification, "authentification");
    }

    /** Page d'administration : comptes et appareils (ADR 0019, ADR 0020). À appeler après {@link #exigerConnexion}. */
    public void activerAdministration(com.medmon.reception.ServeurReception reception,
                                      com.medmon.reception.RegistreRevocations revocations) {
        new RoutesAdmin(this, authentification, reception, revocations).installer(serveur);
    }

    /** Moniteurs et lits occupés (ADR 0030, ADR 0031). */
    public void activerLits(com.medmon.admissions.RegistreSejours registre, com.medmon.moniteurs.Moniteurs moniteurs) {
        new RoutesLits(this, registre, moniteurs).installer(serveur);
    }

    /** Source du JSON renvoyé par /api/sante (compteurs de fonctionnement, pour la supervision et les bancs). */
    public void definirEtatSante(java.util.function.Supplier<String> source) {
        this.etatSante = Objects.requireNonNull(source, "source");
    }

    /** Branche la source des seuils affichés par le tableau de bord (ex. {@code moteur::seuils}). */
    public void definirSeuils(java.util.function.Supplier<Map<TypeParametre, com.medmon.modele.Seuil>> source) {
        this.seuils = Objects.requireNonNull(source, "source");
    }

    private volatile java.util.function.Supplier<java.util.List<com.medmon.modele.Alerte>> alertesNonEnregistrees =
            java.util.List::of;

    /** Alertes affichées avant leur écriture en base (ADR 0033) : ajoutées, sans id, à ce que la base répond. */
    public void definirAlertesNonEnregistrees(java.util.function.Supplier<java.util.List<com.medmon.modele.Alerte>> source) {
        this.alertesNonEnregistrees = Objects.requireNonNull(source, "source");
    }

    /**
     * Les alertes de la base, précédées de celles qui n'y sont pas encore. La mémoire est lue <b>avant</b> la base :
     * une alerte enregistrée entre les deux lectures est dans les deux (on garde celle de la base), jamais dans aucune.
     */
    private java.util.List<com.medmon.modele.Alerte> avecNonEnregistrees(boolean activesSeulement,
            java.util.function.Supplier<java.util.List<com.medmon.modele.Alerte>> base) {
        var enAttente = alertesNonEnregistrees.get();
        var enBase = base.get();
        if (enAttente.isEmpty()) return enBase;
        var connues = new java.util.HashSet<java.util.List<Object>>();
        for (var a : enBase) connues.add(identite(a));
        var toutes = new java.util.ArrayList<com.medmon.modele.Alerte>();
        for (var a : enAttente) {
            if ((a.estActive() || !activesSeulement) && !connues.contains(identite(a))) toutes.add(a);
        }
        toutes.addAll(enBase);
        return toutes;
    }

    /** Ce qui reconnaît une alerte avant et après avoir reçu son id (à la milliseconde, comme la page). */
    private static java.util.List<Object> identite(com.medmon.modele.Alerte a) {
        return java.util.List.of(a.patientId(), a.type(), a.niveau(), a.gravite(), a.debut().toEpochMilli());
    }

    /** Branche les acquittements partagés et le journal d'audit (à appeler avant {@link #demarrer()}). */
    public void definirTraces(com.medmon.persistance.TraceRepository traces) {
        this.traces = Objects.requireNonNull(traces, "traces");
    }

    private volatile java.util.function.Supplier<String> escalades = () -> "[]";
    private volatile java.util.function.LongConsumer surAcquittement = id -> { };
    private volatile com.medmon.interop.ServiceInterop interop;

    /**
     * Branche l'escalade des alertes sans réponse (ADR 0023).
     *
     * @param enCours         JSON des alertes escaladées, pour un écran qui se connecte
     * @param surAcquittement prévenu de chaque acquittement accepté : l'alerte n'escalade plus
     */
    public void definirEscalade(java.util.function.Supplier<String> enCours,
                                java.util.function.LongConsumer surAcquittement) {
        this.escalades = Objects.requireNonNull(enCours, "enCours");
        this.surAcquittement = Objects.requireNonNull(surAcquittement, "surAcquittement");
    }

    /** Branche l'export FHIR et HL7 v2 (ADR 0024). Sans appel, ces routes répondent 404. */
    public void definirInterop(com.medmon.interop.ServiceInterop service) {
        this.interop = Objects.requireNonNull(service, "service");
    }

    private volatile FluxOndes fluxOndes;

    /** Branche les courbes ECG et pouls en direct. Sans appel, la route répond 404 et la page n'affiche pas de tracé. */
    public void definirOndes(FluxOndes flux) { this.fluxOndes = Objects.requireNonNull(flux, "flux"); }

    private volatile com.medmon.admissions.RegistreSejours registre;

    private volatile com.medmon.reception.SuiviSequences sequences;

    /** Mesures perdues par moniteur, pour {@code /api/liaison}. */
    public void definirSequences(com.medmon.reception.SuiviSequences sequences) {
        this.sequences = Objects.requireNonNull(sequences, "sequences");
    }

    /** Branche les séjours en cours : liste, seuils réglés à la main et seuils effectifs d'un séjour. */
    public void definirRegistre(com.medmon.admissions.RegistreSejours registre) {
        this.registre = Objects.requireNonNull(registre, "registre");
        definirSejours(registre::json);
    }

    private volatile java.util.function.Supplier<String> sejours = () -> "[]";

    /** Source du JSON des séjours en cours (identité, pathologie, seuils du patient), ex. {@code registre::json}. */
    /** Séjours enregistrés en base : terminés et leur bilan (ADR 0018). */
    public void definirDepotSejours(com.medmon.persistance.SejourRepository depot) {
        this.depotSejours = Objects.requireNonNull(depot, "depot");
    }

    public void definirSejours(java.util.function.Supplier<String> source) {
        this.sejours = Objects.requireNonNull(source, "source");
    }

    /** Source des dernières mesures de chaque patient et paramètre (ex. {@code pipeline::dernieresMesures}). */
    /**
     * Lectures d'historique en base simultanées (P-12). Mesuré sur le VPS : derrière Cloudflare (HTTP/2), les
     * ≈ 120 requêtes d'historique d'un chargement arrivaient en même temps, prenaient les 8 connexions du pool
     * (« aucune connexion disponible », 39 fois en une heure) et l'enregistrement des alertes, qui se fait dans le
     * fil de l'appareil, attendait : des mesures arrivaient jusqu'à 7 s en retard à l'écran. On garde toujours
     * des connexions pour l'écriture : au-delà de cette limite, une lecture attend son tour (au plus 5 s).
     */
    private volatile java.util.concurrent.Semaphore lecturesBase = new java.util.concurrent.Semaphore(4);

    public void definirLecturesBaseMax(int max) {
        lecturesBase = new java.util.concurrent.Semaphore(max);
    }

    /** Exécute une lecture en base dans la limite des lectures simultanées ; null si l'attente dépasse 5 s. */
    private <T> T lireEnBase(java.util.function.Supplier<T> lecture) {
        java.util.concurrent.Semaphore s = lecturesBase;
        try {
            if (!s.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS)) return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        try {
            return lecture.get();
        } finally {
            s.release();
        }
    }

    /** Courbes récentes en mémoire pour {@code /api/recentes} (alimentées par le diffuseur). */
    public void definirFenetre(FenetreRecente fenetre) {
        this.fenetre = fenetre;
        diffuseur.definirFenetre(fenetre);
    }

    public void definirDernieres(java.util.function.Supplier<java.util.List<com.medmon.modele.Mesure>> source) {
        this.dernieres = Objects.requireNonNull(source, "source");
    }

    /** Diffuseur SSE à brancher sur le pipeline de traitement. */
    public DiffuseurSse diffuseur() {
        return diffuseur;
    }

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
        if (fluxOndes != null) fluxOndes.close();
        diffuseur.close();          // libère d'abord les requêtes SSE en attente
        if (demarre) serveur.stop(0);
        executeur.shutdownNow();
    }

    /** Charge un SSLContext serveur depuis un keystore PKCS12 (délègue à {@link com.medmon.reception.ContexteTls}). */
    public static SSLContext chargerContexteSsl(Path keystore, char[] motDePasse) {
        return com.medmon.reception.ContexteTls.serveur(keystore, motDePasse);
    }

    // ---------------------------------------------------------------- routes

    private void evenements(HttpExchange ex) throws IOException {
        tenirFlux(ex, diffuseur::inscrire, diffuseur::retirer);
    }

    /** GET /api/ondes?patient=IPP : courbes ECG et pouls de ce patient en direct (événements « onde », ADR 0035). */
    private void ondes(HttpExchange ex) throws IOException {
        FluxOndes flux = fluxOndes;
        String patient = parametres(ex.getRequestURI().getRawQuery()).get("patient");
        if (flux == null || patient == null || !com.medmon.protocole.CodecMessage.IDENTIFIANT.matcher(patient).matches()) {
            repondreJson(ex, flux == null ? 404 : 400, Json.erreur(flux == null ? "courbes indisponibles" : "'patient' manquant ou invalide"));
            return;
        }
        tenirFlux(ex, sortie -> flux.inscrire(patient, sortie), client -> flux.retirer(patient, client));
    }

    /** Ouvre un flux d'événements et le garde ouvert jusqu'au départ de l'écran ou à la fin de sa session. */
    private void tenirFlux(HttpExchange ex, java.util.function.Function<OutputStream, DiffuseurSse.Client> inscrire,
                           java.util.function.Consumer<DiffuseurSse.Client> retirer) throws IOException {
        if (!methodeLecture(ex)) return;
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        if (ex.getRequestMethod().equals("HEAD")) {
            ex.sendResponseHeaders(200, -1);
            return;
        }
        ex.sendResponseHeaders(200, 0);
        OutputStream sortie = ex.getResponseBody();
        // Délai de reconnexion conseillé au navigateur, et premier octet pour déclencher "open".
        sortie.write("retry: 3000\n: connecté\n\n".getBytes(StandardCharsets.UTF_8));
        sortie.flush();
        DiffuseurSse.Client client = inscrire.apply(sortie);
        if (client == null) {   // trop de navigateurs connectés (sse.clientsMax)
            ex.close();
            return;
        }
        if (authentification != null) fluxOuverts.put(client, jetonSession(ex));
        try {
            client.attendreFin();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            fluxOuverts.remove(client);
            retirer.accept(client);
            ex.close();
        }
    }

    /** Flux temps réel ouverts et la session qui les a ouverts. */
    private final Map<DiffuseurSse.Client, String> fluxOuverts = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Relit les comptes et coupe les flux temps réel dont la session n'est plus valable (déconnexion, expiration,
     * compte supprimé, rôle retiré). Sans cela, un écran resté ouvert continuerait à recevoir les mesures.
     * Appelée chaque seconde par le poste, et tout de suite après une action d'administration.
     */
    public void verifierSessions() {
        Authentification auth = authentification;
        if (auth == null) return;
        auth.rechargerSiModifie();
        fluxOuverts.forEach((client, jeton) -> {
            if (auth.compte(jeton).filter(c -> c.role().peut(Droit.CONSULTER)).isEmpty()) diffuseur.retirer(client);
        });
    }

    private void alertesActives(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, Json.alertes(avecNonEnregistrees(true, alertes::actives)));
    }

    /** 503 quand le poste ne remplit plus son rôle : un superviseur externe n'a que le code HTTP à regarder. */
    private void sante(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String json = etatSante.get();
        repondreJson(ex, json.contains("\"statut\":\"PANNE\"") ? 503 : 200, json);
    }

    private void alertesRecentes(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        Map<String, String> p = parametres(ex.getRequestURI().getRawQuery());
        int heures;
        try {
            heures = Integer.parseInt(p.getOrDefault("heures", "24"));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'heures' doit être un entier"));
            return;
        }
        if (heures < 1 || heures > 168) {
            repondreJson(ex, 400, Json.erreur("'heures' doit être entre 1 et 168"));
            return;
        }
        Instant depuis = Instant.now().minus(Duration.ofHours(heures));
        repondreJson(ex, 200, Json.alertes(avecNonEnregistrees(false, () -> alertes.recentes(depuis))));
    }

    private void seuilsCourants(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, Json.seuils(seuils.get()));
    }

    private void historique(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        Map<String, String> p = parametres(ex.getRequestURI().getRawQuery());
        String patient = p.get("patient");
        if (patient == null || patient.isBlank()) {
            repondreJson(ex, 400, Json.erreur("paramètre 'patient' obligatoire"));
            return;
        }
        TypeParametre type;
        try {
            type = TypeParametre.valueOf(p.getOrDefault("type", TypeParametre.FREQUENCE_CARDIAQUE.name()));
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur("type inconnu : " + p.get("type")));
            return;
        }
        int minutes;
        try {
            minutes = Integer.parseInt(p.getOrDefault("minutes", "10"));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'minutes' doit être un entier"));
            return;
        }
        if (minutes < 1 || minutes > MINUTES_MAX) {
            repondreJson(ex, 400, Json.erreur("'minutes' doit être entre 1 et " + MINUTES_MAX));
            return;
        }
        Instant maintenant = Instant.now();
        String json = lireEnBase(() -> Json.mesures(
                mesures.historique(patient, type, maintenant.minus(Duration.ofMinutes(minutes)), maintenant)));
        if (json == null) repondreJson(ex, 503, Json.erreur("base occupée, réessayer"));
        else repondreJson(ex, 200, json);
    }

    /** Résumés par minute sur plusieurs heures : au plus 30 jours (≈ 43 000 points par paramètre). */
    /** GET /api/sejours/termines?nombre=50 : dernières sorties, identité et motif de sortie. */
    private void sejoursTermines(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        if (depotSejours == null) {
            repondreJson(ex, 200, "[]");
            return;
        }
        int nombre;
        try {
            nombre = Integer.parseInt(parametres(ex.getRequestURI().getRawQuery()).getOrDefault("nombre", "50"));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'nombre' doit être un entier"));
            return;
        }
        Instant maintenant = Instant.now();
        var defaut = seuils.get();
        repondreJson(ex, 200, Json.tableau(depotSejours.termines(Math.max(1, Math.min(nombre, 500))),
                s -> Json.sejour(s, s.pathologieConnue().seuils(defaut), maintenant)));
    }

    /** GET /api/sejours/bilan?sejour=ID : identité, bilan de chaque paramètre et alertes du séjour. */
    private void bilanSejour(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String id = parametres(ex.getRequestURI().getRawQuery()).get("sejour");
        var s = id == null || depotSejours == null ? null : depotSejours.parId(id).orElse(null);
        if (s == null) {
            repondreJson(ex, 404, Json.erreur("séjour inconnu"));
            return;
        }
        Instant fin = s.sortie() == null ? Instant.now() : s.sortie();
        repondreJson(ex, 200, "{\"sejour\":" + Json.sejour(s,
                        registre == null ? s.pathologieConnue().seuils(seuils.get()) : registre.seuilsDe(s), Instant.now())
                + ",\"parametres\":" + Json.tableau(mesures.bilan(s.id()), Json::bilan)
                + ",\"alertes\":" + Json.alertes(alertes.duPatient(s.patient().ipp(), s.admission(), fin)) + "}");
    }

    /**
     * GET /api/export/bilan?sejour=ID&fuseau=Europe/Paris : le même bilan en PDF, pour un séjour terminé ou en cours.
     * Le document quitte le poste : droit EXPORTER et trace au journal d'audit, comme l'export FHIR.
     */
    private void exporterBilan(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        Map<String, String> p = parametres(ex.getRequestURI().getRawQuery());
        String id = p.get("sejour");
        var s = id == null || depotSejours == null ? null : depotSejours.parId(id).orElse(null);
        if (s == null) {
            repondreJson(ex, 404, Json.erreur("séjour inconnu"));
            return;
        }
        java.time.ZoneId fuseau;
        try {
            fuseau = java.time.ZoneId.of(p.getOrDefault("fuseau", ""));
        } catch (java.time.DateTimeException e) {
            fuseau = java.time.ZoneId.systemDefault();
        }
        java.time.ZoneId zone = fuseau;
        Instant maintenant = Instant.now();
        String qui = utilisateur(ex);
        byte[] pdf = lireEnBase(() -> {
            var bilan = s.enCours() ? java.util.List.<com.medmon.modele.BilanParametre>of() : mesures.bilan(s.id());
            // Séjour en cours, ou terminé depuis moins de quelques minutes : bilan pas encore enregistré.
            if (bilan.isEmpty()) {
                bilan = new com.medmon.persistance.BilansSejours(mesures, depotSejours, java.time.Clock.systemUTC())
                        .provisoire(s, s.enCours() ? maintenant : s.sortie());
            }
            return com.medmon.export.BilanPdf.creer(s, bilan,
                    registre == null ? s.pathologieConnue().seuils(seuils.get()) : registre.seuilsDe(s),
                    alertes.duPatient(s.patient().ipp(), s.admission(), s.enCours() ? maintenant : s.sortie()), maintenant, zone, qui);
        });
        if (pdf == null) {
            repondreJson(ex, 503, Json.erreur("base occupée, réessayer"));
            return;
        }
        noterAudit(ex, qui, "EXPORT_PDF", "séjour " + com.medmon.securite.PourJournal.nettoyer(s.id()) + ", patient "
                + com.medmon.securite.PourJournal.nettoyer(s.patient().ipp()));
        ex.getResponseHeaders().set("Content-Type", "application/pdf");
        // Pas de nom de patient dans le nom du fichier : il reste dans l'historique du navigateur et les téléchargements.
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"bilan-" + s.id().replaceAll("[^A-Za-z0-9_-]", "_") + ".pdf\"");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        envoyer(ex, 200, compresserSiUtile(ex, pdf));
    }

    /** GET /api/sejours/mouvements?sejour=ID : parcours du patient (services, chambres, moniteurs), dans l'ordre. */
    private void mouvementsSejour(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String id = parametres(ex.getRequestURI().getRawQuery()).get("sejour");
        if (id == null || depotSejours == null) {
            repondreJson(ex, 404, Json.erreur("séjour inconnu"));
            return;
        }
        repondreJson(ex, 200, Json.tableau(depotSejours.mouvements(id), Json::mouvement));
    }

    /** GET /api/liaison?patient=ID : mesures reçues et perdues par le moniteur du patient ({@code null} : non numérotées). */
    private void liaison(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String patient = parametres(ex.getRequestURI().getRawQuery()).get("patient");
        if (patient == null) {
            repondreJson(ex, 400, Json.erreur("'patient' est obligatoire"));
            return;
        }
        var s = sequences;
        repondreJson(ex, 200, s == null ? "null" : s.duPatient(patient).map(Json::liaison).orElse("null"));
    }

    /** GET /api/alertes/contexte?id=N : l'alerte et les mesures de tous les paramètres 5 min avant et après. */
    private void contexteAlerte(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        long id;
        try {
            id = Long.parseLong(parametres(ex.getRequestURI().getRawQuery()).getOrDefault("id", ""));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'id' doit être un entier"));
            return;
        }
        var a = alertes.parId(id).orElse(null);
        if (a == null) {
            repondreJson(ex, 404, Json.erreur("alerte inconnue"));
            return;
        }
        Instant de = a.debut().minus(com.medmon.persistance.Conservation.AUTOUR_ALERTE);
        Instant a2 = a.debut().plus(com.medmon.persistance.Conservation.AUTOUR_ALERTE);
        java.util.List<com.medmon.modele.Mesure> l = mesures.contexte(id);
        boolean capture = !l.isEmpty();
        if (!capture) {
            // Pas encore copié (moins de 10 min) : on lit le détail courant.
            l = new java.util.ArrayList<>();
            for (TypeParametre t : TypeParametre.values()) l.addAll(mesures.historique(a.patientId(), t, de, a2));
        }
        java.util.List<com.medmon.modele.Mesure> autour = l.stream().filter(m -> !m.horodatage().isBefore(de) && !m.horodatage().isAfter(a2)).toList();
        repondreJson(ex, 200, "{\"alerte\":" + Json.alerte(a) + ",\"garde\":" + capture
                + ",\"mesures\":" + Json.mesures(autour) + "}");
    }

    private void tendance(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        Map<String, String> p = parametres(ex.getRequestURI().getRawQuery());
        String patient = p.get("patient");
        if (patient == null || patient.isBlank()) {
            repondreJson(ex, 400, Json.erreur("paramètre 'patient' obligatoire"));
            return;
        }
        TypeParametre type;
        int heures;
        try {
            type = TypeParametre.valueOf(p.getOrDefault("type", TypeParametre.FREQUENCE_CARDIAQUE.name()));
            heures = Integer.parseInt(p.getOrDefault("heures", "24"));
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur("'type' ou 'heures' invalide"));
            return;
        }
        if (heures < 1 || heures > 30 * 24) {
            repondreJson(ex, 400, Json.erreur("'heures' doit être entre 1 et " + 30 * 24));
            return;
        }
        int pas;
        try {
            pas = Integer.parseInt(p.getOrDefault("pas", "1"));
        } catch (NumberFormatException e) {
            pas = 0;
        }
        if (pas < 1 || pas > 24 * 60) {
            repondreJson(ex, 400, Json.erreur("'pas' : minutes par point, entre 1 et " + 24 * 60));
            return;
        }
        Duration groupe = Duration.ofMinutes(pas);
        Instant maintenant = Instant.now();
        Instant depuis = maintenant.minus(Duration.ofHours(heures));
        String json = lireEnBase(() -> {
            java.util.List<com.medmon.modele.AgregatMinute> l = new java.util.ArrayList<>(
                    mesures.tendance(patient, type, depuis, maintenant));
            if (groupe.toMinutes() >= 60) {
                // Au-delà du budget de stockage, il ne reste que les résumés par heure (ADR 0016) : ils complètent le début.
                Instant premiere = l.isEmpty() ? maintenant : l.getFirst().minute();
                l.addAll(0, mesures.tendanceHoraire(patient, type, depuis, maintenant).stream()
                        .filter(a -> !a.minute().plus(Duration.ofHours(1)).isAfter(premiere)).toList());
            }
            return Json.agregats(com.medmon.modele.AgregatMinute.regrouper(l, groupe));
        });
        if (json == null) repondreJson(ex, 503, Json.erreur("base occupée, réessayer"));
        else repondreJson(ex, 200, json);
    }

    private void statique(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        String chemin = ex.getRequestURI().getPath();   // déjà décodé : "%2e%2e" devient ".." et est refusé
        boolean admin = compte(ex).filter(c -> c.role().peut(Droit.ADMINISTRER)).isPresent();
        if (chemin.equals("/admin.html") && !admin) {
            rediriger(ex, "/");
            return;
        }
        if (admin && (chemin.equals("/") || chemin.equals("/index.html"))) {
            rediriger(ex, "/admin.html");   // l'administrateur n'a pas accès aux patients
            return;
        }
        if (chemin.equals("/")) chemin = "/index.html";
        String relatif = chemin.substring(1);
        String extension = relatif.substring(relatif.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String typeContenu = TYPES_CONTENU.get(extension);
        if (!CHEMIN_SUR.matcher(relatif).matches() || relatif.contains("..") || typeContenu == null) {
            repondreTexte(ex, 404, "introuvable");
            return;
        }
        byte[] contenu;
        try (InputStream in = ServeurWeb.class.getResourceAsStream(RACINE_STATIQUE + relatif)) {
            if (in == null) {
                repondreTexte(ex, 404, "introuvable");
                return;
            }
            contenu = in.readAllBytes();
        }
        ex.getResponseHeaders().set("Content-Type", typeContenu);
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        // Empreinte du fichier (P-03) : à la visite suivante, le navigateur demande « a-t-il changé ? » et reçoit
        // 304 sans corps au lieu de retélécharger app.js et style.css. no-cache garde la vérification à chaque fois.
        String etag = "\"" + Integer.toHexString(java.util.Arrays.hashCode(contenu)) + "-" + contenu.length + "\"";
        ex.getResponseHeaders().set("ETag", etag);
        if (etag.equals(ex.getRequestHeaders().getFirst("If-None-Match"))) {
            ex.sendResponseHeaders(304, -1);
            ex.close();
            return;
        }
        if (!extension.equals("png") && !extension.equals("woff2")) contenu = compresserSiUtile(ex, contenu);
        if (extension.equals("html")) {
            ex.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'");
        }
        envoyer(ex, 200, contenu);
    }

    // ---------------------------------------------------------------- acquittement et audit

    /**
     * POST /api/alertes/acquitter (id=...) : le soignant connecté prend l'alerte en compte. Enregistré en base,
     * noté au journal d'audit et diffusé à tous les écrans. Exige l'en-tête {@code X-Medmon-Action} : un autre
     * site ne peut pas l'envoyer sans requête préalable CORS (refusée), en plus du cookie SameSite=Strict.
     */
    private void acquitter(HttpExchange ex) throws IOException {
        if (!actionAutorisee(ex)) return;
        var t = traces;
        if (t == null) {
            repondreJson(ex, 503, Json.erreur("acquittement indisponible"));
            return;
        }
        byte[] corps = ex.getRequestBody().readNBytes(TAILLE_MAX_FORMULAIRE + 1);
        long id;
        try {
            id = Long.parseLong(parametres(new String(corps, StandardCharsets.UTF_8)).getOrDefault("id", ""));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'id' doit être un entier"));
            return;
        }
        String qui = utilisateur(ex);
        Instant maintenant = Instant.now();
        if (!t.acquitter(id, qui, maintenant)) {
            repondreJson(ex, 409, Json.erreur("alerte inconnue, terminée ou déjà acquittée"));
            return;
        }
        var acquittement = new com.medmon.modele.Acquittement(id, qui, maintenant);
        surAcquittement.accept(id);
        noterAudit(ex, qui, "ACQUITTEMENT", "alerte " + id);
        diffuseur.publierAcquittement(acquittement);
        repondreJson(ex, 200, Json.acquittement(acquittement));
    }

    /**
     * POST /api/seuils/patient : {@code patient}, {@code type}, puis {@code min}, {@code max}, {@code critiqueMin} et
     * {@code critiqueMax} (vide : pas de limite critique), ou {@code retablir=1} pour revenir aux seuils de la
     * pathologie. Noté au journal d'audit ; tous les écrans reçoivent les nouveaux seuils par l'événement « sejour ».
     */
    private void reglerSeuil(HttpExchange ex) throws IOException {
        if (!actionAutorisee(ex)) return;
        var r = registre;
        if (r == null) {
            repondreJson(ex, 503, Json.erreur("réglage des seuils indisponible"));
            return;
        }
        Map<String, String> p = formulaire(ex);
        String patient = p.get("patient");
        String qui = utilisateur(ex);
        try {
            TypeParametre type = typeParametre(p.get("type"));
            String reglage;
            if ("1".equals(p.get("retablir"))) {
                r.retablirSeuil(patient, type);
                reglage = type.libelle() + " : retour aux seuils de la pathologie";
            } else {
                var seuil = seuilSaisi(p);
                r.reglerSeuil(patient, seuil, qui);
                reglage = com.medmon.modele.ReglageSeuil.resume(seuil);
            }
            String sejour = r.sejourDe(patient).map(com.medmon.patients.Sejour::id).orElse("?");
            noterAudit(ex, qui, "REGLAGE_SEUIL", "séjour " + sejour + ", " + reglage);
            repondreJson(ex, 200, "{\"ok\":true}");
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur(e.getMessage()));
        } catch (com.medmon.persistance.PersistanceException e) {
            LOG.log(Level.SEVERE, "réglage de seuil non enregistré", e);
            repondreJson(ex, 503, Json.erreur("réglage non enregistré : base de données indisponible, réessayer"));
        }
    }

    /** GET /api/seuils/service : seuils en vigueur, valeurs de la configuration et auteurs des réglages. */
    private void seuilsService(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var r = registre;
        if (r == null) repondreJson(ex, 503, Json.erreur("réglage des seuils indisponible"));
        else repondreJson(ex, 200, r.jsonSeuilsService());
    }

    /** GET /api/seuils/service/effet : combien de patients changeraient de seuil, sans rien enregistrer. */
    private void effetSeuilService(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var r = registre;
        if (r == null) {
            repondreJson(ex, 503, Json.erreur("réglage des seuils indisponible"));
            return;
        }
        try {
            repondreJson(ex, 200, Json.effetService(r.effetSeuilService(seuilSaisi(parametres(ex.getRequestURI().getRawQuery())))));
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur(e.getMessage()));
        }
    }

    /**
     * POST /api/seuils/service/regler : mêmes champs que pour un patient, sans {@code patient}. Remettre la valeur de
     * la configuration efface le réglage. Tous les écrans sont prévenus par l'événement « seuils ».
     */
    private void reglerSeuilService(HttpExchange ex) throws IOException {
        if (!actionAutorisee(ex)) return;
        var r = registre;
        if (r == null) {
            repondreJson(ex, 503, Json.erreur("réglage des seuils indisponible"));
            return;
        }
        String qui = utilisateur(ex);
        try {
            var seuil = seuilSaisi(formulaire(ex));
            r.reglerSeuilService(seuil, qui);
            noterAudit(ex, qui, "REGLAGE_SEUIL", "tout le service, " + com.medmon.modele.ReglageSeuil.resume(seuil));
            repondreJson(ex, 200, "{\"ok\":true}");
        } catch (IllegalArgumentException e) {
            repondreJson(ex, 400, Json.erreur(e.getMessage()));
        } catch (com.medmon.persistance.PersistanceException e) {
            LOG.log(Level.SEVERE, "réglage de seuil du service non enregistré", e);
            repondreJson(ex, 503, Json.erreur("réglage non enregistré : base de données indisponible, réessayer"));
        }
    }

    private static com.medmon.modele.Seuil seuilSaisi(Map<String, String> p) {
        return new com.medmon.modele.Seuil(typeParametre(p.get("type")), limite(p, "min"), limite(p, "max"),
                limite(p, "critiqueMin"), limite(p, "critiqueMax"));
    }

    private static TypeParametre typeParametre(String nom) {
        try {
            return TypeParametre.valueOf(String.valueOf(nom));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("paramètre inconnu");
        }
    }

    /** Limite saisie : virgule ou point ; vide = NaN (absente). */
    private static double limite(Map<String, String> p, String champ) {
        String v = p.getOrDefault(champ, "").strip().replace(',', '.');
        if (v.isEmpty()) return Double.NaN;
        if (!v.matches("[0-9]{1,3}(\\.[0-9])?")) throw new IllegalArgumentException("saisir un nombre, avec une décimale au plus");
        return Double.parseDouble(v);
    }

    /** Vrai pour un POST venu de nos pages (protection CSRF) ; sinon répond 405 ou 403 et renvoie faux. */
    static boolean actionAutorisee(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            ex.getResponseHeaders().set("Allow", "POST");
            repondreTexte(ex, 405, "méthode non autorisée");
            return false;
        }
        if (!origineAutorisee(ex) || ex.getRequestHeaders().getFirst("X-Medmon-Action") == null) {
            repondreJson(ex, 403, Json.erreur("requête refusée"));
            return false;
        }
        return true;
    }

    /** Champs du formulaire envoyé en POST. */
    static Map<String, String> formulaire(HttpExchange ex) throws IOException {
        return parametres(new String(ex.getRequestBody().readNBytes(TAILLE_MAX_FORMULAIRE + 1), StandardCharsets.UTF_8));
    }

    private void acquittements(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var t = traces;
        repondreJson(ex, 200, t == null ? "[]"
                : Json.tableau(java.util.List.copyOf(t.acquittementsActifs().values()), Json::acquittement));
    }

    /** GET /api/dernieres : dernière mesure de chaque patient et paramètre (mémoire, aucune requête en base). */
    private void dernieres(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, Json.mesures(dernieres.get()));
    }

    /**
     * GET /api/recentes?secondes=60 : courbes récentes de tous les patients surveillés, en une réponse
     * (mémoire, aucune requête en base). Remplace les ≈ 6 requêtes /api/historique par carte au chargement (P-01).
     */
    private void recentes(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        FenetreRecente f = fenetre;
        if (f == null) {
            repondreJson(ex, 200, "[]");
            return;
        }
        long secondes;
        try {
            secondes = Long.parseLong(parametres(ex.getRequestURI().getRawQuery()).getOrDefault("secondes", "60"));
        } catch (NumberFormatException e) {
            repondreJson(ex, 400, Json.erreur("'secondes' doit être un entier"));
            return;
        }
        if (secondes < 1 || secondes > f.duree().toSeconds()) {
            repondreJson(ex, 400, Json.erreur("'secondes' doit être entre 1 et " + f.duree().toSeconds()));
            return;
        }
        java.util.Set<String> surveilles = new java.util.HashSet<>();
        for (com.medmon.modele.Mesure m : dernieres.get()) surveilles.add(m.patientId());
        repondreJson(ex, 200, f.json(Instant.now().minusSeconds(secondes), surveilles.isEmpty() ? null : surveilles));
    }

    /** GET /api/sejours : patients hospitalisés (identité, motif, seuils adaptés). Données de santé : session exigée. */
    private void sejours(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, sejours.get());
    }

    /** GET /api/escalades : alertes escaladées et toujours sans acquittement. */
    private void escalades(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        repondreJson(ex, 200, escalades.get());
    }

    /** GET /fhir/... : ressources HL7 FHIR R4 en lecture seule (Patient, Encounter, Observation). */
    private void fhir(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var service = interop;
        if (service == null) {
            repondreJson(ex, 404, Json.erreur("interopérabilité désactivée (interop.active)"));
            return;
        }
        String requete = ex.getRequestURI().getRawQuery();
        Map<String, String> p = parametres(requete);
        // « date » peut être répété (ge puis le) : parametres() ne garde que le premier.
        if (requete != null) {
            for (String paire : requete.split("&")) {
                if (paire.startsWith("date=")) {
                    com.medmon.interop.ServiceInterop.ajouterBorne(p, parametres(paire).getOrDefault("date", ""));
                }
            }
        }
        String hote = ex.getRequestHeaders().getFirst("Host");
        String base = "https://" + (hote == null ? "localhost:" + port() : hote) + "/fhir";
        String chemin = ex.getRequestURI().getPath().substring("/fhir".length());
        repondreInterop(ex, lireEnBase(() -> service.fhir(base, chemin, p)), "EXPORT_FHIR", chemin);
    }

    /** GET /hl7/oru?patient=IPP : dernières constantes en message HL7 v2.6 ORU^R01. */
    private void hl7(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var service = interop;
        if (service == null) {
            repondreJson(ex, 404, Json.erreur("interopérabilité désactivée (interop.active)"));
            return;
        }
        repondreInterop(ex, service.oru(parametres(ex.getRequestURI().getRawQuery())), "EXPORT_HL7", "/oru");
    }

    /** Des données de patient sortent du poste : chaque export est noté au journal d'audit (qui, quoi, quel patient). */
    private void repondreInterop(HttpExchange ex, com.medmon.interop.ServiceInterop.Reponse r, String action, String chemin)
            throws IOException {
        if (r == null) {
            repondreJson(ex, 503, Json.erreur("base occupée, réessayer"));
            return;
        }
        if (r.patient() != null) {
            noterAudit(ex, utilisateur(ex), action,
                    com.medmon.securite.PourJournal.nettoyer(chemin) + ", patient " + com.medmon.securite.PourJournal.nettoyer(r.patient()));
        }
        ex.getResponseHeaders().set("Content-Type", r.type());
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        envoyer(ex, r.statut(), compresserSiUtile(ex, r.corps().getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Le journal est lu par l'administrateur, qui n'a pas accès aux patients : des messages du SIH (admission, sortie,
     * décès...), il ne voit que le numéro de séjour, ni la pathologie ni l'issue.
     */
    private static com.medmon.modele.EntreeAudit sansDonneeDeSante(com.medmon.modele.EntreeAudit e) {
        if (!"SIH".equals(e.utilisateur()) || e.detail() == null) return e;
        String sejour = e.detail().split("[,(:]", 2)[0].strip();
        return new com.medmon.modele.EntreeAudit(e.horodatage(), e.utilisateur(), e.action(), sejour, e.adresse());
    }

    private void journalAudit(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        var t = traces;
        repondreJson(ex, 200, t == null ? "[]" : Json.tableau(t.audit(200), e -> Json.audit(sansDonneeDeSante(e))));
    }

    /** Compte connecté et son rôle ; vide sans session ou si la connexion n'est pas exigée. */
    private java.util.Optional<Authentification.Compte> compte(HttpExchange ex) {
        Authentification auth = authentification;
        return auth == null ? java.util.Optional.empty() : auth.compte(jetonSession(ex));
    }

    /** Identifiant du soignant connecté, ou « poste » si la connexion n'est pas exigée. */
    String utilisateur(HttpExchange ex) {
        Authentification auth = authentification;
        return auth == null ? "poste" : auth.session(jetonSession(ex)).orElse("inconnu");
    }

    /** Journal d'audit : une panne de la base ne doit pas empêcher l'action elle-même. */
    void noterAudit(HttpExchange ex, String qui, String action, String detail) {
        var t = traces;
        if (t == null) return;
        try {
            t.noter(new com.medmon.modele.EntreeAudit(Instant.now(), qui, action, detail,
                    adresseClient(ex)));
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "journal d'audit indisponible : " + action + " " + detail + " par " + qui, e);
        }
    }

    // ---------------------------------------------------------------- connexion des soignants

    /** POST /api/connexion (formulaire identifiant + motdepasse) : ouvre une session et redirige vers /. */
    private void connexion(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            ex.getResponseHeaders().set("Allow", "POST");
            repondreTexte(ex, 405, "méthode non autorisée");
            return;
        }
        Authentification auth = authentification;
        if (auth == null) {
            rediriger(ex, "/");
            return;
        }
        if (!origineAutorisee(ex)) {
            repondreTexte(ex, 403, "origine refusée");
            return;
        }
        byte[] corps = ex.getRequestBody().readNBytes(TAILLE_MAX_FORMULAIRE + 1);
        if (corps.length > TAILLE_MAX_FORMULAIRE) {
            repondreTexte(ex, 413, "formulaire trop long");
            return;
        }
        Map<String, String> f = parametres(new String(corps, StandardCharsets.UTF_8));
        Authentification.Resultat r = auth.connecter(f.getOrDefault("identifiant", "").strip(),
                f.getOrDefault("motdepasse", "").toCharArray(), adresseClient(ex));
        switch (r) {
            case Authentification.Resultat.Reussie(String jeton) -> {
                ex.getResponseHeaders().add("Set-Cookie", COOKIE_SESSION + "=" + jeton + "; Path=/; Max-Age="
                        + auth.dureeSession().toSeconds() + "; Secure; HttpOnly; SameSite=Strict");
                String qui = com.medmon.securite.PourJournal.nettoyer(f.get("identifiant"));
                LOG.info(() -> "connexion de « " + qui + " »");
                noterAudit(ex, qui, "CONNEXION", null);
                rediriger(ex, "/");
            }
            case Authentification.Resultat.Refusee() -> {
                String qui = com.medmon.securite.PourJournal.nettoyer(f.get("identifiant"));
                LOG.warning(() -> "connexion refusée pour « " + qui + " » depuis "
                        + adresseClient(ex));
                noterAudit(ex, qui, "CONNEXION_REFUSEE", "identifiants invalides");
                rediriger(ex, "/connexion.html?erreur=identifiants");
            }
            case Authentification.Resultat.Bloquee(var reste) -> {
                noterAudit(ex, com.medmon.securite.PourJournal.nettoyer(f.get("identifiant")), "CONNEXION_REFUSEE",
                        "compte bloqué après trop d'échecs");
                rediriger(ex, "/connexion.html?erreur=bloque");
            }
        }
    }

    /** POST /api/deconnexion : ferme la session et renvoie vers la page de connexion. */
    private void deconnexion(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            ex.getResponseHeaders().set("Allow", "POST");
            repondreTexte(ex, 405, "méthode non autorisée");
            return;
        }
        Authentification auth = authentification;
        if (auth != null) {
            String qui = auth.session(jetonSession(ex)).orElse(null);
            auth.deconnecter(jetonSession(ex));
            if (qui != null) noterAudit(ex, qui, "DECONNEXION", null);
        }
        ex.getResponseHeaders().add("Set-Cookie", COOKIE_SESSION + "=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Strict");
        rediriger(ex, "/connexion.html");
    }

    /**
     * GET /api/session : compte connecté, son rôle et ses droits. Si la connexion n'est pas exigée, l'identifiant et le
     * rôle sont nuls et les droits sont ceux d'un médecin (poste de démonstration ouvert).
     */
    private void session(HttpExchange ex) throws IOException {
        if (!methodeLecture(ex)) return;
        Authentification auth = authentification;
        Authentification.Compte c = compte(ex).orElse(null);
        if (auth != null && c == null) {   // session fermée entre-temps
            refuserSansSession(ex);
            return;
        }
        Role role = c == null ? null : c.role();
        repondreJson(ex, 200, "{\"identifiant\":" + Json.texte(c == null ? null : c.identifiant())
                + ",\"role\":" + Json.texte(role == null ? null : role.name())
                + ",\"droits\":" + Json.tableau(java.util.List.copyOf((role == null ? Role.MEDECIN : role).droits()),
                        d -> Json.texte(d.name())) + "}");
    }

    private static String jetonSession(HttpExchange ex) {
        for (String entete : ex.getRequestHeaders().getOrDefault("Cookie", java.util.List.of())) {
            for (String morceau : entete.split(";")) {
                String m = morceau.strip();
                if (m.startsWith(COOKIE_SESSION + "=")) return m.substring(COOKIE_SESSION.length() + 1);
            }
        }
        return null;
    }

    /** Refuse un formulaire posté depuis un autre site (en-tête Origin d'un autre hôte). */
    private static boolean origineAutorisee(HttpExchange ex) {
        String origine = ex.getRequestHeaders().getFirst("Origin");
        String hote = ex.getRequestHeaders().getFirst("Host");
        if (origine == null || origine.equals("null")) return origine == null;
        return hote != null && origine.equals("https://" + hote);
    }

    private static void rediriger(HttpExchange ex, String destination) throws IOException {
        ex.getResponseHeaders().set("Location", destination);
        envoyer(ex, 303, new byte[0]);
    }

    // ---------------------------------------------------------------- utilitaires HTTP

    @FunctionalInterface
    interface Traitement {
        void traiter(HttpExchange ex) throws IOException;
    }

    /** Route qui montre des données de patients. */
    private HttpHandler protege(Traitement t) { return protege(Droit.CONSULTER, t); }

    /**
     * Route réservée aux comptes qui ont ce droit (si la connexion est exigée). Vérifié ici, sur le serveur, à chaque
     * requête : cacher un bouton dans la page ne protège rien.
     *
     * @param droit null : une session suffit, quel que soit le rôle
     */
    HttpHandler protege(Droit droit, Traitement t) {
        return publique(ex -> {
            if (authentification == null) {
                if (droit == Droit.ADMINISTRER) {   // sans connexion, personne n'est administrateur
                    repondreJson(ex, 403, Json.erreur("administration fermée : la connexion n'est pas exigée"));
                    return;
                }
            } else if (!FICHIERS_PUBLICS.contains(ex.getRequestURI().getPath())) {
                Authentification.Compte c = compte(ex).orElse(null);
                if (c == null) {
                    refuserSansSession(ex);
                    return;
                }
                if (droit != null && !c.role().peut(droit)) {
                    noterAudit(ex, c.identifiant(), "ACCES_REFUSE", ex.getRequestURI().getPath());
                    repondreJson(ex, 403, Json.erreur("réservé à un autre rôle que « " + c.role().libelle() + " »"));
                    return;
                }
            }
            t.traiter(ex);
        });
    }

    /** Page ou fichier HTML : redirection vers la connexion ; API et flux SSE : 401. */
    private static void refuserSansSession(HttpExchange ex) throws IOException {
        String chemin = ex.getRequestURI().getPath();
        if (chemin.equals("/") || chemin.endsWith(".html")) {
            ex.getResponseHeaders().set("Location", "/connexion.html");
            envoyer(ex, 303, new byte[0]);
        } else {
            repondreJson(ex, 401, Json.erreur("connexion requise"));
        }
    }

    /** Journalise les erreurs, ajoute les en-têtes de sécurité et garantit la fermeture de l'échange. */
    private static HttpHandler publique(Traitement t) {
        return ex -> {
            try (ex) {
                var h = ex.getResponseHeaders();
                h.set("X-Content-Type-Options", "nosniff");
                h.set("Strict-Transport-Security", "max-age=31536000");   // HTTPS seulement, même plus tard
                h.set("X-Frame-Options", "DENY");                         // pas d'inclusion dans une autre page
                // same-origin et non no-referrer : avec no-referrer, Chromium envoie « Origin: null » sur le formulaire
                // de connexion, que la protection CSRF refuse (connexion impossible dans un vrai navigateur).
                // same-origin ne transmet toujours rien aux autres sites.
                h.set("Referrer-Policy", "same-origin");
                h.set("Cross-Origin-Opener-Policy", "same-origin");
                h.set("Cross-Origin-Resource-Policy", "same-origin");
                h.set("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=()");
                t.traiter(ex);
            } catch (IOException e) {
                LOG.log(Level.FINE, "échange interrompu : " + ex.getRequestURI(), e);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "erreur sur " + ex.getRequestURI(), e);
                try {
                    repondreJson(ex, 500, Json.erreur("erreur interne"));
                } catch (IOException | RuntimeException ignoree) {
                    // en-têtes déjà envoyés ou client parti : rien de plus à faire
                }
            }
        };
    }

    /** N'accepte que GET et HEAD ; répond 405 sinon. */
    static boolean methodeLecture(HttpExchange ex) throws IOException {
        String m = ex.getRequestMethod();
        if (m.equals("GET") || m.equals("HEAD")) return true;
        ex.getResponseHeaders().set("Allow", "GET, HEAD");
        repondreTexte(ex, 405, "méthode non autorisée");
        return false;
    }

    static void repondreJson(HttpExchange ex, int statut, String json) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        envoyer(ex, statut, compresserSiUtile(ex, json.getBytes(StandardCharsets.UTF_8)));
    }

    /** En dessous, gzip ne gagne presque rien (un paquet TCP) et coûte du CPU. */
    static final int TAILLE_MIN_COMPRESSION = 1400;

    /**
     * Compresse en gzip si le navigateur l'accepte et que le corps est assez gros (P-03) : le JSON des mesures
     * se réduit d'un facteur 5 à 10, ce qui compte sur une liaison lente (4G, Wi-Fi d'hôpital, tunnel).
     */
    static byte[] compresserSiUtile(HttpExchange ex, byte[] corps) throws IOException {
        ex.getResponseHeaders().add("Vary", "Accept-Encoding");
        String accepte = ex.getRequestHeaders().getFirst("Accept-Encoding");
        if (corps.length < TAILLE_MIN_COMPRESSION || accepte == null || !accepte.toLowerCase(Locale.ROOT).contains("gzip")) {
            return corps;
        }
        java.io.ByteArrayOutputStream sortie = new java.io.ByteArrayOutputStream(corps.length / 4 + 64);
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(sortie)) {
            gz.write(corps);
        }
        ex.getResponseHeaders().set("Content-Encoding", "gzip");
        return sortie.toByteArray();
    }

    private static void repondreTexte(HttpExchange ex, int statut, String texte) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        envoyer(ex, statut, texte.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * À appeler avant de répondre. Un refus (401, 403...) part souvent sans que le corps du POST ait été lu : s'il arrive
     * après la réponse, la requête suivante de la même connexion peut rester sans réponse (vu 1 fois sur 16 dans RolesTest).
     */
    public static void viderRequete(HttpExchange ex) throws IOException {
        if (ex.getRequestBody().readNBytes(TAILLE_MAX_FORMULAIRE + 1).length > TAILLE_MAX_FORMULAIRE) {
            ex.getResponseHeaders().set("Connection", "close");   // trop long pour être lu : connexion abandonnée
        }
    }

    private static void envoyer(HttpExchange ex, int statut, byte[] corps) throws IOException {
        viderRequete(ex);
        if (ex.getRequestMethod().equals("HEAD")) {
            ex.sendResponseHeaders(statut, -1);
            return;
        }
        ex.sendResponseHeaders(statut, corps.length == 0 ? -1 : corps.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(corps);
        }
    }

    static Map<String, String> parametres(String requete) {
        Map<String, String> p = new HashMap<>();
        if (requete == null || requete.isEmpty()) return p;
        for (String paire : requete.split("&")) {
            int i = paire.indexOf('=');
            String cle = i < 0 ? paire : paire.substring(0, i);
            String valeur = i < 0 ? "" : paire.substring(i + 1);
            try {
                p.putIfAbsent(URLDecoder.decode(cle, StandardCharsets.UTF_8),
                        URLDecoder.decode(valeur, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                // encodage % invalide : paramètre ignoré
            }
        }
        return p;
    }
}
