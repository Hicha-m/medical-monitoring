package com.medmon.reception;

import com.medmon.modele.Mesure;
import com.medmon.protocole.CodecMessage;
import com.medmon.protocole.FormatInvalideException;
import com.medmon.traitement.ConsommateurMesures;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Serveur de réception des mesures : socket TLS, une connexion persistante par appareil
 * (protocole décrit dans docs/protocole.md).
 * <p>
 * Chaque connexion est traitée par un thread virtuel : plusieurs appareils peuvent envoyer
 * en même temps sans bloquer les autres, et sans coût d'un thread système par appareil.
 * Une ligne invalide (format incorrect ou plus de {@value #TAILLE_MAX_LIGNE} caractères)
 * est journalisée puis ignorée ; la connexion reste ouverte.
 */
public final class ServeurReception implements AutoCloseable {
    /** Longueur maximale d'une ligne (sans le '\n') ; au-delà, la ligne est rejetée. */
    public static final int TAILLE_MAX_LIGNE = 1024;

    private static final System.Logger JOURNAL = System.getLogger(ServeurReception.class.getName());

    /**
     * Réglages de la réception (clés reception.* de la configuration).
     *
     * @param tailleMaxLigne      longueur maximale d'une ligne
     * @param connexionsMax       connexions simultanées au-delà desquelles une nouvelle connexion est refusée
     * @param delaiInactiviteMs   un appareil muet plus longtemps est déconnecté (0 = jamais)
     * @param threadsVirtuels     un thread virtuel par connexion (sinon un thread système)
     */
    public record Reglages(int tailleMaxLigne, int connexionsMax, int delaiInactiviteMs, boolean threadsVirtuels) {
        public static final Reglages PAR_DEFAUT = new Reglages(TAILLE_MAX_LIGNE, 10_000, 10_000, true);
    }

    private final int portDemande;
    private final SSLContext contexteTls;
    private final ConsommateurMesures consommateur;
    private final Reglages reglages;

    private final ExecutorService executeur;
    private final AtomicLong connexionsRefusees = new AtomicLong();
    private final AtomicLong deconnexionsInactivite = new AtomicLong();
    private final Set<Socket> connexions = ConcurrentHashMap.newKeySet();
    /** Certificat présenté sur chaque connexion ouverte (seulement si l'identité est vérifiée). */
    private final java.util.Map<Socket, Liaison> liaisons = new ConcurrentHashMap<>();
    private volatile RegistreRevocations revocations;

    /**
     * Un appareil connecté et son certificat (page d'administration).
     *
     * @param serie      numéro de série du certificat, en hexadécimal
     * @param expiration fin de validité du certificat
     */
    public record Liaison(String appareilId, String serie, java.time.Instant expiration, java.time.Instant depuis,
                          String adresse) {}

    private final AtomicLong mesuresRecues = new AtomicLong();
    private final AtomicLong lignesRejetees = new AtomicLong();
    private final AtomicLong connexionsActives = new AtomicLong();

    private volatile SSLServerSocket socketServeur;
    private volatile boolean arrete;

    /** TLS mutuel : chaque appareil doit présenter un certificat signé par l'autorité du service. */
    private volatile boolean certificatClientExige;
    /** Le CN du certificat doit être égal à l'appareilId de chaque message (pas d'usurpation). */
    private volatile boolean identiteVerifiee;
    private final AtomicLong usurpationsRefusees = new AtomicLong();

    /** Contrôles de vraisemblance (horloge, plage, débit, attache appareil → patient, révocation). */
    private volatile ControlesMesures controles = ControlesMesures.PAR_DEFAUT;
    private final ControlesMesures.Attaches attaches = new ControlesMesures.Attaches();
    private volatile java.time.Clock horloge = java.time.Clock.systemUTC();
    private final AtomicLong mesuresInvraisemblables = new AtomicLong();
    private final AtomicLong mesuresLimitees = new AtomicLong();
    private final AtomicLong incoherencesPatient = new AtomicLong();
    private final AtomicLong appareilsRevoquesRefuses = new AtomicLong();

    private final SuiviSequences sequences = new SuiviSequences();

    /** Destinataire des messages du SIH (null : ils sont refusés). */
    private volatile com.medmon.patients.ConsommateurAdmissions admissions;
    /** Identités (CN) autorisées à envoyer des messages du SIH quand l'identité est vérifiée. */
    private volatile Set<String> sourcesAdmission = Set.of("SIH");
    /** Destinataire des courbes ECG et pouls (null : elles sont ignorées). */
    private volatile java.util.function.Consumer<com.medmon.modele.Onde> ondes;
    private final AtomicLong ondesRefusees = new AtomicLong();
    private final AtomicLong messagesSih = new AtomicLong();
    private final AtomicLong messagesSihRefuses = new AtomicLong();

    public ServeurReception(int port, SSLContext contexteTls, ConsommateurMesures consommateur) {
        this(port, contexteTls, consommateur, Reglages.PAR_DEFAUT);
    }

    public ServeurReception(int port, SSLContext contexteTls, ConsommateurMesures consommateur, Reglages reglages) {
        this.portDemande = port;
        this.contexteTls = Objects.requireNonNull(contexteTls, "contexteTls");
        this.consommateur = Objects.requireNonNull(consommateur, "consommateur");
        this.reglages = Objects.requireNonNull(reglages, "reglages");
        this.executeur = reglages.threadsVirtuels()
                ? Executors.newVirtualThreadPerTaskExecutor()
                : Executors.newThreadPerTaskExecutor(Thread.ofPlatform().name("reception-", 0).factory());
    }

    /**
     * Active le TLS mutuel (à appeler avant {@link #demarrer()}) : un appareil sans certificat valide
     * est refusé pendant la négociation TLS. Le contexte TLS doit avoir été créé avec un truststore.
     *
     * @param verifierIdentite si vrai, une ligne dont l'appareilId diffère du CN du certificat est rejetée
     */
    public synchronized void exigerCertificatClient(boolean verifierIdentite) {
        if (socketServeur != null) throw new IllegalStateException("à appeler avant demarrer()");
        this.certificatClientExige = true;
        this.identiteVerifiee = verifierIdentite;
    }

    /** Remplace les contrôles de vraisemblance (à appeler avant {@link #demarrer()}). */
    public synchronized void appliquerControles(ControlesMesures nouveaux) {
        if (socketServeur != null) throw new IllegalStateException("à appeler avant demarrer()");
        this.controles = Objects.requireNonNull(nouveaux, "controles");
    }

    /**
     * Accepte les messages du SIH (ADMISSION, SORTIE, RECENSEMENT) sur le port des mesures. Avec le TLS mutuel et la
     * vérification d'identité, seuls les certificats dont le CN est dans {@code sources} peuvent en envoyer : un
     * appareil ne peut pas déclarer une admission.
     */
    public void accepterAdmissions(com.medmon.patients.ConsommateurAdmissions consommateur, Set<String> sources) {
        this.admissions = Objects.requireNonNull(consommateur, "consommateur");
        this.sourcesAdmission = Set.copyOf(sources);
    }

    /**
     * Branche la liste des certificats révoqués, modifiable en marche (ADR 0020). Une révocation coupe tout de suite
     * les connexions ouvertes avec ce certificat ; l'appareil est ensuite refusé à chaque tentative.
     */
    public void definirRevocations(RegistreRevocations registre) {
        this.revocations = Objects.requireNonNull(registre, "registre");
        registre.aChaqueRevocation(r -> liaisons.forEach((socket, l) -> {
            if (r.concerne(l.appareilId(), l.serie())) {
                JOURNAL.log(System.Logger.Level.WARNING, "Appareil révoqué " + l.appareilId() + " : connexion coupée");
                couper(socket);
            }
        }));
    }

    public void definirOndes(java.util.function.Consumer<com.medmon.modele.Onde> destinataire) {
        this.ondes = Objects.requireNonNull(destinataire, "destinataire");
    }

    /** Courbes refusées (format, certificat, horloge, patient, débit). */
    public long ondesRefusees() { return ondesRefusees.get(); }

    /** Appareils connectés avec un certificat vérifié, par identifiant. */
    public java.util.List<Liaison> liaisons() {
        return liaisons.values().stream().sorted(java.util.Comparator.comparing(Liaison::appareilId)).toList();
    }

    /**
     * Connexion d'un moniteur, connecté ou non (ADR 0031).
     *
     * @param depuis         connecté (ou déconnecté) depuis
     * @param derniereMesure dernière mesure acceptée, null si aucune depuis le démarrage du poste
     * @param dernierPatient patient (IPP) de cette mesure
     */
    public record EtatLiaison(boolean connecte, java.time.Instant depuis, java.time.Instant derniereMesure,
                              String dernierPatient) {}

    private final SuiviMoniteurs suivi = new SuiviMoniteurs();

    /** Tous les moniteurs vus depuis le démarrage, par identifiant. */
    public java.util.Map<String, EtatLiaison> etatsLiaisons() { return suivi.etats(); }

    /** Tous les certificats de cet appareil sont-ils refusés ? */
    public boolean estRevoque(String appareilId) { return estRevoque(controles, appareilId, null); }

    private boolean estRevoque(ControlesMesures c, String appareilId, String serie) {
        RegistreRevocations r = revocations;
        return c.estRevoque(appareilId) || r != null && r.estRevoque(appareilId, serie);
    }

    /** SSLSocket.close() attendrait le close_notify tant qu'un thread lit la socket : on coupe d'abord l'entrée. */
    private static void couper(Socket s) {
        try { s.shutdownInput(); } catch (IOException ignoree) { /* fermeture best-effort */ }
        try { s.close(); } catch (IOException ignoree) { /* fermeture best-effort */ }
    }

    /** Messages du SIH acceptés. */
    public long messagesSih() { return messagesSih.get(); }

    /** Messages du SIH refusés (source non autorisée, format invalide). */
    public long messagesSihRefuses() { return messagesSihRefuses.get(); }

    /** Attaches appareil → patient (le registre des séjours les met à jour). */
    public ControlesMesures.Attaches attaches() { return attaches; }

    /** Pour les tests : horloge de référence du contrôle d'horodatage. */
    void utiliserHorloge(java.time.Clock h) { this.horloge = Objects.requireNonNull(h); }

    /** Mesures refusées : valeur hors plage physiologique ou horodatage trop éloigné de l'horloge du serveur. */
    public long mesuresInvraisemblables() { return mesuresInvraisemblables.get(); }

    /** Mesures perdues en route, comptées d'après les numéros de séquence. */
    public SuiviSequences sequences() { return sequences; }

    /** Mesures jetées parce qu'un appareil dépassait son débit maximal. */
    public long mesuresLimitees() { return mesuresLimitees.get(); }

    /** Mesures refusées parce que l'appareil annonçait un autre patient (ou une autre chambre) que le sien. */
    public long incoherencesPatient() { return incoherencesPatient.get(); }

    /** Connexions refusées parce que l'appareil est révoqué. */
    public long appareilsRevoquesRefuses() { return appareilsRevoquesRefuses.get(); }

    /** Lignes rejetées parce que l'appareilId ne correspond pas au certificat de l'appareil. */
    public long usurpationsRefusees() { return usurpationsRefusees.get(); }

    /** Ouvre la socket d'écoute puis lance l'acceptation des connexions dans son propre thread (non bloquant). */
    public synchronized void demarrer() throws IOException {
        if (socketServeur != null) throw new IllegalStateException("serveur déjà démarré");
        if (arrete) throw new IllegalStateException("serveur arrêté");
        SSLServerSocket ecoute = (SSLServerSocket) contexteTls.getServerSocketFactory().createServerSocket(portDemande);
        ecoute.setEnabledProtocols(ContexteTls.PROTOCOLES);
        ecoute.setNeedClientAuth(certificatClientExige);
        socketServeur = ecoute;
        Thread accepteur = new Thread(this::boucleAcceptation, "reception-acceptation");
        accepteur.setDaemon(true);
        accepteur.start();
        JOURNAL.log(System.Logger.Level.INFO, "Réception des mesures en écoute sur le port " + port());
    }

    /** Port réel d'écoute (utile quand le port demandé vaut 0). */
    public int port() {
        SSLServerSocket s = socketServeur;
        if (s == null) throw new IllegalStateException("serveur non démarré");
        return s.getLocalPort();
    }

    public long mesuresRecues() { return mesuresRecues.get(); }

    public long lignesRejetees() { return lignesRejetees.get(); }

    public long connexionsActives() { return connexionsActives.get(); }

    public long connexionsRefusees() { return connexionsRefusees.get(); }

    public long deconnexionsInactivite() { return deconnexionsInactivite.get(); }

    private void boucleAcceptation() {
        while (!arrete) {
            try {
                Socket socket = socketServeur.accept();
                if (connexionsActives.get() >= reglages.connexionsMax()) {
                    // Protection mémoire : au-delà de la limite, on refuse plutôt que de s'effondrer.
                    if (connexionsRefusees.incrementAndGet() % 100 == 1) {
                        JOURNAL.log(System.Logger.Level.WARNING, "Connexion refusée : " + reglages.connexionsMax()
                                + " appareils déjà connectés (reception.connexionsMax)");
                    }
                    try { socket.close(); } catch (IOException ignoree) { /* best-effort */ }
                    continue;
                }
                connexionsActives.incrementAndGet();
                executeur.execute(() -> traiterConnexion((SSLSocket) socket));
            } catch (IOException e) {
                if (!arrete) JOURNAL.log(System.Logger.Level.WARNING, "Erreur d'acceptation : " + e.getMessage());
            } catch (java.util.concurrent.RejectedExecutionException e) {
                // close() en cours : l'exécuteur n'accepte plus de tâches
                return;
            }
        }
    }

    private void traiterConnexion(SSLSocket socket) {
        SocketAddress distante = socket.getRemoteSocketAddress();
        connexions.add(socket);
        JOURNAL.log(System.Logger.Level.DEBUG, "Appareil connecté : {0}", distante);
        try (socket; SuiviMoniteurs.Connexion moniteur = suivi.connexion(); Reader lecteur = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            // Délai d'inactivité : read() lève SocketTimeoutException si l'appareil ne dit plus rien.
            socket.setSoTimeout(reglages.delaiInactiviteMs());
            // getSession() termine la négociation TLS (refusée si le certificat de l'appareil est invalide).
            String identite = identiteVerifiee ? ContexteTls.nomCommunDistant(socket.getSession()) : null;
            if (identiteVerifiee && identite == null) {
                JOURNAL.log(System.Logger.Level.WARNING, "Appareil sans certificat valide, connexion fermée : " + distante);
                return;
            }
            ControlesMesures c = controles;
            String serie = null;
            if (identite != null) {
                var certificat = ContexteTls.certificatDistant(socket.getSession());
                serie = ContexteTls.serieDistante(socket.getSession());
                // Inscrire avant de vérifier : une révocation faite entre les deux trouve la connexion et la coupe.
                liaisons.put(socket, new Liaison(identite, serie, certificat.getNotAfter().toInstant(),
                        java.time.Instant.now(), socket.getInetAddress().getHostAddress()));
            }
            if (estRevoque(c, identite, serie)) {
                // L'appareil réessaie sans cesse : une ligne de journal sur 100 suffit.
                if (appareilsRevoquesRefuses.incrementAndGet() % 100 == 1) {
                    JOURNAL.log(System.Logger.Level.WARNING, "Appareil révoqué " + identite + ", connexion fermée : " + distante);
                }
                return;
            }
            if (identite != null && !sourcesAdmission.contains(identite)) moniteur.identifier(identite);
            ControlesMesures.Debit debit = new ControlesMesures.Debit(c.mesuresMaxParSeconde());
            // Le SIH envoie tout son recensement d'un coup à la connexion (1000 lits = 1000 lignes) : débit à part.
            ControlesMesures.Debit debitSih = new ControlesMesures.Debit(DEBIT_SIH);
            // Courbes à part : un moniteur qui en envoie trop ne doit pas faire jeter ses mesures.
            ControlesMesures.Debit debitOndes = new ControlesMesures.Debit(DEBIT_ONDES);
            LecteurLignes lignes = new LecteurLignes(lecteur, reglages.tailleMaxLigne());
            String ligne;
            while (!socket.isClosed() && (ligne = lignes.lire()) != null) {   // fermée : appareil révoqué en cours de route
                if (!lignes.derniereTropLongue() && com.medmon.patients.CodecAdmission.estMessageSih(ligne)) {
                    traiterMessageSih(ligne, distante, identite, debitSih);
                } else if (!lignes.derniereTropLongue() && com.medmon.protocole.CodecOnde.estOnde(ligne)) {
                    traiterOnde(ligne, distante, identite, c, debitOndes);
                } else {
                    traiterLigne(ligne, lignes.derniereTropLongue(), distante, identite, c, debit, moniteur);
                }
            }
        } catch (java.net.SocketTimeoutException e) {
            deconnexionsInactivite.incrementAndGet();
            JOURNAL.log(System.Logger.Level.WARNING, "Appareil muet depuis " + reglages.delaiInactiviteMs()
                    + " ms, connexion fermée : " + distante);
        } catch (SocketException e) {
            if (!arrete) JOURNAL.log(System.Logger.Level.INFO, "Connexion interrompue ({0}) : {1}", distante, e.getMessage());
        } catch (IOException e) {
            if (!arrete) JOURNAL.log(System.Logger.Level.WARNING, "Erreur sur la connexion " + distante + " : " + e.getMessage());
        } finally {
            connexions.remove(socket);
            liaisons.remove(socket);
            connexionsActives.decrementAndGet();
            JOURNAL.log(System.Logger.Level.DEBUG, "Appareil déconnecté : {0}", distante);
        }
    }

    private void traiterLigne(String ligne, boolean tropLongue, SocketAddress distante, String identite,
                              ControlesMesures c, ControlesMesures.Debit debit, SuiviMoniteurs.Connexion moniteur) {
        if (tropLongue) {
            lignesRejetees.incrementAndGet();
            JOURNAL.log(System.Logger.Level.WARNING,
                    "Ligne rejetée de " + distante + " : plus de " + reglages.tailleMaxLigne() + " caractères");
            return;
        }
        if (ligne.isEmpty()) return; // ligne vide (ex. keep-alive) : ignorée sans compter de rejet
        CodecMessage.Message message;
        try {
            message = CodecMessage.decoderMessage(ligne);
        } catch (FormatInvalideException e) {
            lignesRejetees.incrementAndGet();
            JOURNAL.log(System.Logger.Level.WARNING, "Ligne rejetée de " + distante + " : "
                    + com.medmon.securite.PourJournal.nettoyer(e.getMessage()));
            return;
        }
        Mesure mesure = message.mesure();
        boolean numerotee = message.numero() != null && (identite == null || identite.equals(mesure.appareilId()));
        // Le numéro est noté avant les refus : une mesure reçue puis refusée a son propre compteur, elle n'est pas « perdue ».
        if (numerotee) {
            long manquantes = sequences.arrivee(mesure.appareilId(), message.numero(), java.time.Instant.now());
            if (manquantes > 0) {
                JOURNAL.log(System.Logger.Level.INFO, mesure.appareilId() + " : " + manquantes + " mesure(s) perdue(s) avant le n° "
                        + message.numero().sequence());
            }
        }
        // Le débit est compté avant tout autre contrôle : un flot de lignes refusées coûte aussi.
        if (!debit.accepter()) {
            lignesRejetees.incrementAndGet();
            if (mesuresLimitees.incrementAndGet() % 1000 == 1) {
                JOURNAL.log(System.Logger.Level.WARNING, "Débit dépassé par " + mesure.appareilId() + " (" + distante
                        + ") : plus de " + c.mesuresMaxParSeconde() + " mesures/s, mesures jetées");
            }
            return;
        }
        if (identite != null && !identite.equals(mesure.appareilId())) {
            lignesRejetees.incrementAndGet();
            if (usurpationsRefusees.incrementAndGet() % 100 == 1) {
                JOURNAL.log(System.Logger.Level.WARNING, "Ligne rejetée de " + distante + " : le certificat est celui de "
                        + identite + " mais la mesure se dit de " + mesure.appareilId());
            }
            return;
        }
        if (estRevoque(c, mesure.appareilId(), null)) {   // sans TLS mutuel, l'identité n'est connue que par le message
            lignesRejetees.incrementAndGet();
            appareilsRevoquesRefuses.incrementAndGet();
            return;
        }
        var invraisemblable = c.verifier(mesure, horloge);
        if (invraisemblable.isPresent()) {
            lignesRejetees.incrementAndGet();
            if (mesuresInvraisemblables.incrementAndGet() % 100 == 1) {
                JOURNAL.log(System.Logger.Level.WARNING, "Mesure refusée de " + mesure.appareilId() + " : " + invraisemblable.get());
            }
            return;
        }
        if (c.verrouillerPatient() && !attaches.coherente(mesure)) {
            lignesRejetees.incrementAndGet();
            if (incoherencesPatient.incrementAndGet() % 100 == 1) {
                JOURNAL.log(System.Logger.Level.WARNING, "Mesure refusée : " + mesure.appareilId()
                        + " est attaché à un autre patient que " + mesure.patientId());
            }
            return;
        }
        mesuresRecues.incrementAndGet();
        if (numerotee) sequences.acceptee(mesure.appareilId(), mesure.patientId(), java.time.Instant.now());
        moniteur.mesure(mesure.appareilId(), mesure.patientId());
        try {
            consommateur.consommer(mesure);
        } catch (RuntimeException e) {
            JOURNAL.log(System.Logger.Level.ERROR, "Erreur du consommateur pour une mesure de " + distante, e);
        }
    }

    /** Morceaux de courbe acceptés par seconde et par connexion : deux courbes par quart de seconde, x5 de marge. */
    static final int DEBIT_ONDES = 40;

    /**
     * Courbe ECG ou pouls (ADR 0035). Mêmes contrôles qu'une mesure (certificat, horloge, patient), mais un chemin à
     * part : elle ne passe ni par les alertes ni par la base.
     */
    private void traiterOnde(String ligne, SocketAddress distante, String identite, ControlesMesures c,
                             ControlesMesures.Debit debit) {
        var destinataire = ondes;
        if (destinataire == null) return;
        String refus = null;
        com.medmon.modele.Onde onde = null;
        if (!debit.accepter()) refus = "débit des courbes dépassé";
        else {
            try {
                onde = com.medmon.protocole.CodecOnde.decoder(ligne);
                if (identite != null && !identite.equals(onde.appareilId())) {
                    usurpationsRefusees.incrementAndGet();
                    refus = "le certificat est celui de " + identite + " mais la courbe se dit de " + onde.appareilId();
                } else if (estRevoque(c, onde.appareilId(), null)) refus = "appareil révoqué";
                else refus = c.verifierHorloge(onde.debut(), horloge).orElse(null);
                if (refus == null && c.verrouillerPatient()
                        && !attaches.coherente(onde.appareilId(), onde.patientId(), onde.chambre())) {
                    incoherencesPatient.incrementAndGet();
                    refus = onde.appareilId() + " est attaché à un autre patient que " + onde.patientId();
                }
            } catch (FormatInvalideException e) {
                refus = com.medmon.securite.PourJournal.nettoyer(e.getMessage());
            }
        }
        if (refus != null) {
            lignesRejetees.incrementAndGet();
            if (ondesRefusees.incrementAndGet() % 100 == 1) {
                JOURNAL.log(System.Logger.Level.WARNING, "Courbe refusée de " + distante + " : " + refus);
            }
            return;
        }
        try {
            destinataire.accept(onde);
        } catch (RuntimeException e) {
            JOURNAL.log(System.Logger.Level.ERROR, "Erreur d'affichage d'une courbe de " + distante, e);
        }
    }

    /** Messages du SIH acceptés par seconde et par connexion. */
    static final int DEBIT_SIH = 2000;

    private void traiterMessageSih(String ligne, SocketAddress distante, String identite, ControlesMesures.Debit debit) {
        var destinataire = admissions;
        String refus = null;
        if (destinataire == null) refus = "ce poste n'accepte pas de messages du SIH";
        else if (identiteVerifiee && !sourcesAdmission.contains(identite)) refus = "le certificat " + identite + " n'est pas celui du SIH";
        else if (!debit.accepter()) refus = "débit du SIH dépassé";
        com.medmon.patients.CodecAdmission.Message message = null;
        if (refus == null) {
            try {
                message = com.medmon.patients.CodecAdmission.decoder(ligne);
            } catch (FormatInvalideException e) {
                refus = "format invalide (" + e.getMessage() + ")";
            }
        }
        if (refus != null) {
            lignesRejetees.incrementAndGet();
            if (messagesSihRefuses.incrementAndGet() % 100 == 1) {
                JOURNAL.log(System.Logger.Level.WARNING, "Message du SIH refusé de " + distante + " : "
                        + com.medmon.securite.PourJournal.nettoyer(refus));
            }
            return;
        }
        messagesSih.incrementAndGet();
        try {
            destinataire.recevoir(message);
        } catch (RuntimeException e) {
            JOURNAL.log(System.Logger.Level.ERROR, "Erreur du registre des séjours pour un message de " + distante, e);
        }
    }

    /** Arrête l'acceptation, ferme toutes les connexions et attend la fin des threads de connexion. */
    @Override
    public void close() {
        synchronized (this) {
            if (arrete) return;
            arrete = true;
        }
        SSLServerSocket s = socketServeur;
        if (s != null) {
            try { s.close(); } catch (IOException ignoree) { /* fermeture best-effort */ }
        }
        for (Socket c : connexions) {
            couper(c);
        }
        executeur.shutdown();
        try {
            if (!executeur.awaitTermination(5, TimeUnit.SECONDS)) executeur.shutdownNow();
        } catch (InterruptedException e) {
            executeur.shutdownNow();
            Thread.currentThread().interrupt();
        }
        JOURNAL.log(System.Logger.Level.INFO, "Réception des mesures arrêtée");
    }

    /**
     * Lit des lignes terminées par '\n' (un '\r' final est retiré) en bornant la mémoire :
     * au-delà de la taille maximale, le reste de la ligne est lu et jeté, et la ligne est signalée trop longue.
     */
    static final class LecteurLignes {
        private final Reader lecteur;
        private final int tailleMax;
        private final StringBuilder tampon = new StringBuilder();
        private boolean derniereTropLongue;

        LecteurLignes(Reader lecteur, int tailleMax) {
            this.lecteur = lecteur;
            this.tailleMax = tailleMax;
        }

        /** Ligne suivante (tronquée si trop longue), ou null en fin de flux. */
        String lire() throws IOException {
            tampon.setLength(0);
            derniereTropLongue = false;
            boolean luQuelqueChose = false;
            int c;
            while ((c = lecteur.read()) != -1) {
                luQuelqueChose = true;
                if (c == '\n') return terminer();
                if (tampon.length() <= tailleMax) {
                    tampon.append((char) c);
                } else {
                    derniereTropLongue = true;
                }
            }
            return luQuelqueChose ? terminer() : null;
        }

        private String terminer() {
            int n = tampon.length();
            if (n > 0 && tampon.charAt(n - 1) == '\r') tampon.setLength(--n);
            if (n > tailleMax) derniereTropLongue = true;
            return tampon.toString();
        }

        boolean derniereTropLongue() { return derniereTropLongue; }
    }
}
