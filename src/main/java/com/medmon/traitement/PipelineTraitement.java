package com.medmon.traitement;

import com.medmon.diffusion.DiffuseurEvenements;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Traitement de chaque mesure reçue, dans cet ordre :
 * <ol>
 *   <li>diffusion de la mesure au tableau de bord (prioritaire) ;</li>
 *   <li>évaluation des alertes et diffusion immédiate (fermeture d'abord, puis ouverture) ; leur écriture en base
 *       est confiée à un autre thread (ADR 0033) ;</li>
 *   <li>enregistrement de la mesure dans l'historique.</li>
 * </ol>
 * Une erreur de la base (ou de la diffusion) est journalisée et n'interrompt pas la suite.
 * Thread-safe : l'étape 2 est sérialisée par couple (patient, type).
 *
 * <p>Écriture des alertes : une alerte est affichée <b>avant</b> d'être écrite, donc sans numéro. Elle attend dans une
 * file, dans l'ordre des événements. L'écrivain l'enregistre (quelques millisecondes plus tard quand la base va bien),
 * puis la diffuse de nouveau avec son numéro : c'est lui qui permet de l'acquitter. Une base lente ou en panne ne
 * retarde donc jamais une alerte, et l'écriture est réessayée jusqu'à ce qu'elle réussisse.</p>
 *
 * <p>Perte de signal : le pipeline note l'heure de réception de la dernière mesure de chaque
 * (patient, type). {@link #verifierSignaux(Instant)}, appelée chaque seconde par le poste de surveillance,
 * lève une alerte SIGNAL_PERDU quand ce délai dépasse {@link ReglesAlerte#delaiPerteSignal()}.
 * L'alerte est enregistrée et diffusée comme les autres, même si aucun navigateur n'est ouvert,
 * et se ferme à la mesure suivante.</p>
 */
public final class PipelineTraitement implements ConsommateurMesures {
    private static final Logger LOG = Logger.getLogger(PipelineTraitement.class.getName());

    private final MoteurAlertes moteur;
    private final MesureRepository mesureRepository;
    private final AlerteRepository alerteRepository;
    private final DiffuseurEvenements diffuseur;
    // ReentrantLock et non synchronized : en Java 21, un thread virtuel qui attend (base, pool) dans un bloc
    // synchronized bloque aussi son thread porteur. Avec 1000 appareils, les quelques porteurs étaient
    // tous bloqués et le débit tombait à ~25 mesures/s (mesure D-02, docs/decisions.md).
    private final ConcurrentHashMap<String, ReentrantLock> verrous = new ConcurrentHashMap<>();

    /** Mesure la plus récente par (patient, type), avec l'heure de réception du serveur. */
    private record DernierSignal(Mesure mesure, Instant recueA) {}

    /**
     * Ordre d'arrivée d'une série (patient, type), protégé par le verrou de la série (ADR 0028). Garde les derniers
     * horodatages pour reconnaître une mesure renvoyée, et depuis quand la série n'a reçu que des mesures tardives.
     */
    private static final class Ordre {
        final long[] vus = new long[HORODATAGES_GARDES];
        int position;
        long tardivesDepuisNanos;
        boolean tardives;

        boolean dejaVu(long t) {
            for (long v : vus) if (v == t) return true;
            return false;
        }

        void noter(long t) {
            vus[position] = t;
            position = (position + 1) % vus.length;
        }
    }

    /** Le poste refuse une mesure de plus de 30 s : à 1 Hz, 40 horodatages couvrent toute cette fenêtre. */
    static final int HORODATAGES_GARDES = 40;
    /**
     * Des mesures « tardives » pendant plus longtemps que cela ne sont pas du retard : l'horloge du moniteur a été
     * reculée. On repart alors de la nouvelle heure, pour ne pas laisser le patient sans surveillance.
     */
    static final Duration RECALAGE_HORLOGE = Duration.ofSeconds(5);

    private final ConcurrentHashMap<String, Ordre> ordres = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong doublons = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong tardives = new java.util.concurrent.atomic.AtomicLong();

    /** Mesures reçues deux fois (même patient, même paramètre, même horodatage) et ignorées. */
    public long doublons() { return doublons.get(); }

    /** Mesures arrivées après une plus récente : gardées dans l'historique, sans effet sur la valeur actuelle. */
    public long mesuresTardives() { return tardives.get(); }

    private final ConcurrentHashMap<String, DernierSignal> derniersSignaux = new ConcurrentHashMap<>();

    /**
     * Dit si l'on attend des mesures de ce patient. Un patient sorti n'en envoie plus : son silence n'est pas une
     * perte de signal. Par défaut, tout le monde (un patient inconnu du SIH est surveillé comme les autres).
     */
    private volatile java.util.function.Predicate<String> signalAttendu = id -> true;

    public void definirSignalAttendu(java.util.function.Predicate<String> attendu) {
        this.signalAttendu = Objects.requireNonNull(attendu, "attendu");
    }

    /** Une écriture d'alerte à faire : ouverture (alerte encore sans id) ou fermeture (avec id et fin). */
    private static final class Ecriture {
        final Alerte alerte;
        final long depuisNanos = System.nanoTime();
        int echecs;   // lu et modifié sous verrouEcriture

        Ecriture(Alerte alerte) { this.alerte = alerte; }
    }

    /** Écritures d'alertes à faire, dans l'ordre des événements. Seul le détenteur de verrouEcriture en retire. */
    private final ConcurrentLinkedDeque<Ecriture> ecritures = new ConcurrentLinkedDeque<>();
    /**
     * Alertes affichées mais pas encore enregistrées : clé = l'alerte telle qu'ouverte (sans id), valeur = sa version
     * courante (fermée ou changée de chambre entre-temps). Modifié sous le verrou de la série.
     */
    private final ConcurrentHashMap<Alerte, Alerte> nonEnregistrees = new ConcurrentHashMap<>();
    private final ReentrantLock verrouEcriture = new ReentrantLock();
    private final Executor ecrivain;
    /** Un passage de l'écrivain est déjà prévu : inutile d'en demander un autre. */
    private final AtomicBoolean passagePrevu = new AtomicBoolean();
    private boolean basePanneSignalee;   // sous verrouEcriture : une ligne de journal par panne, pas une par essai

    /** Après tant d'échecs, une écriture passe derrière les autres : une ligne que la base refuse ne bloque pas la file. */
    static final int ECHECS_AVANT_REPORT = 10;

    /** Écrit les alertes dans le thread appelant, juste après leur diffusion (tests, démonstrations). */
    public PipelineTraitement(MoteurAlertes moteur, MesureRepository mesureRepository,
                              AlerteRepository alerteRepository, DiffuseurEvenements diffuseur) {
        this(moteur, mesureRepository, alerteRepository, diffuseur, Runnable::run);
    }

    /** @param ecrivain exécute les écritures d'alertes en base ; un seul thread, à part, pour que rien ne l'attende */
    public PipelineTraitement(MoteurAlertes moteur, MesureRepository mesureRepository,
                              AlerteRepository alerteRepository, DiffuseurEvenements diffuseur, Executor ecrivain) {
        this.ecrivain = Objects.requireNonNull(ecrivain, "ecrivain");
        this.moteur = Objects.requireNonNull(moteur, "moteur");
        this.mesureRepository = Objects.requireNonNull(mesureRepository, "mesureRepository");
        this.alerteRepository = Objects.requireNonNull(alerteRepository, "alerteRepository");
        this.diffuseur = Objects.requireNonNull(diffuseur, "diffuseur");
    }

    @Override
    public void consommer(Mesure mesure) {
        String cle = cle(mesure);
        ReentrantLock verrou = verrou(cle);
        verrou.lock();
        try {
            // 0) Doublon : ignoré. Tardive : pour la courbe et l'historique seulement.
            long t = mesure.horodatage().toEpochMilli();
            Ordre ordre = ordres.computeIfAbsent(cle, k -> new Ordre());
            if (ordre.dejaVu(t)) {
                doublons.incrementAndGet();
                return;
            }
            ordre.noter(t);
            boolean tardive = estTardive(ordre, derniersSignaux.get(cle), mesure);

            // 1) Le tableau de bord d'abord (il range lui-même une mesure tardive à sa place dans la courbe).
            try {
                diffuseur.publierMesure(mesure);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "diffusion de la mesure impossible : " + mesure, e);
            }
            if (tardive) {
                tardives.incrementAndGet();
                enregistrer(mesure);
                return;
            }

            // 2) Alertes.
            derniersSignaux.put(cle, new DernierSignal(mesure, Instant.now()));
            moteur.signalRetabli(mesure.patientId(), mesure.type(), mesure.horodatage())
                    .ifPresent(this::traiterFermeture);
            ResultatEvaluation resultat = moteur.evaluer(mesure);
            resultat.alerteFermee().ifPresent(this::traiterFermeture);
            resultat.alerteOuverte().ifPresent(this::traiterOuverture);
        } finally {
            verrou.unlock();
        }
        demanderEcriture();

        // 3) Historique.
        enregistrer(mesure);
    }

    private static boolean estTardive(Ordre ordre, DernierSignal dernier, Mesure mesure) {
        if (dernier == null || !mesure.horodatage().isBefore(dernier.mesure().horodatage())) {
            ordre.tardives = false;
            return false;
        }
        long maintenant = System.nanoTime();
        if (!ordre.tardives) {
            ordre.tardives = true;
            ordre.tardivesDepuisNanos = maintenant;
        }
        if (maintenant - ordre.tardivesDepuisNanos < RECALAGE_HORLOGE.toNanos()) return true;
        ordre.tardives = false;
        LOG.warning(() -> "horloge reculée sur " + mesure.appareilId() + " : la surveillance repart de sa nouvelle heure");
        return false;
    }

    private void enregistrer(Mesure mesure) {
        try {
            mesureRepository.enregistrer(mesure);
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "enregistrement de la mesure impossible : " + mesure, e);
        }
    }

    /**
     * Lève une alerte SIGNAL_PERDU pour chaque (patient, type) sans mesure depuis le délai configuré.
     * Sans effet si la perte de signal est désactivée (délai 0).
     *
     * @param maintenant heure courante du serveur
     * @return nombre d'alertes ouvertes par cet appel
     */
    public int verifierSignaux(Instant maintenant) {
        if (!moteur.regles().perteSignalActivee()) return 0;
        int ouvertes = 0;
        for (Map.Entry<String, DernierSignal> e : derniersSignaux.entrySet()) {
            DernierSignal d = e.getValue();
            Duration delai = moteur.regles().delaiPerteSignal(d.mesure().type());   // selon la fréquence du paramètre
            if (delai.isZero()) continue;
            if (Duration.between(d.recueA(), maintenant).compareTo(delai) < 0) continue;
            if (!signalAttendu.test(d.mesure().patientId())) {
                derniersSignaux.remove(e.getKey(), d);   // patient sorti : on cesse de l'attendre
                continue;
            }
            ReentrantLock verrou = verrou(e.getKey());
            verrou.lock();
            try {
                // Une mesure a pu arriver entre-temps : on relit sous le verrou.
                if (derniersSignaux.get(e.getKey()) != d) continue;
                Mesure m = d.mesure();
                var ouverte = moteur.signalPerdu(m.patientId(), m.chambre(), m.type(), m.horodatage(), m.valeur());
                if (ouverte.isPresent()) {
                    traiterOuverture(ouverte.get());
                    ouvertes++;
                }
            } finally {
                verrou.unlock();
            }
        }
        demanderEcriture();
        return ouvertes;
    }

    private static String cle(Mesure m) {
        return m.patientId() + "|" + m.type().name();
    }

    private ReentrantLock verrou(String cle) {
        return verrous.computeIfAbsent(cle, k -> new ReentrantLock());
    }

    private void traiterOuverture(Alerte ouverte) {
        nonEnregistrees.put(ouverte, ouverte);
        publierAlerte(ouverte);   // l'écran d'abord
        ecritures.add(new Ecriture(ouverte));
    }

    private void traiterFermeture(Alerte fermee) {
        if (fermee.id() == null) {
            // Ouverture pas encore enregistrée : la fermeture sera écrite avec elle.
            Alerte courante = nonEnregistrees.computeIfPresent(fermee.fermee(null),
                    (k, v) -> fermee.dansChambre(v.chambre()));
            if (courante == null) LOG.warning("fermeture d'une alerte inconnue de la base : " + fermee);
            publierAlerte(courante == null ? fermee : courante);
        } else {
            publierAlerte(fermee);
            ecritures.add(new Ecriture(fermee));
        }
    }

    /**
     * Prévient l'écrivain qu'il y a des alertes à enregistrer ; rend la main sans attendre la base. Appelée aussi
     * chaque seconde par le poste de surveillance, pour réessayer après une panne. Ne jamais l'appeler en tenant le
     * verrou d'une série : avec un écrivain direct, il en prend d'autres.
     */
    public void demanderEcriture() {
        if (ecritures.isEmpty() || !passagePrevu.compareAndSet(false, true)) return;
        try {
            ecrivain.execute(() -> {
                passagePrevu.set(false);   // avant de lire la file : une alerte ajoutée ensuite redemande un passage
                ecrireAlertes();
            });
        } catch (RejectedExecutionException e) {
            passagePrevu.set(false);       // arrêt du poste : ecrireAlertes() est appelée une dernière fois
        }
    }

    /**
     * Enregistre en base les alertes en attente, dans l'ordre. S'arrête au premier échec (base en panne) : ce qui reste
     * attend le passage suivant, rien n'est perdu. Aucun verrou de série n'est tenu pendant une requête : les mesures
     * du patient continuent d'arriver à l'écran.
     *
     * @return nombre d'alertes enregistrées ou fermées en base
     */
    public int ecrireAlertes() {
        int ecrites = 0;
        verrouEcriture.lock();
        try {
            Ecriture e;
            while ((e = ecritures.peekFirst()) != null) {
                try {
                    if (e.alerte.id() == null) enregistrerOuverture(e);
                    else {
                        alerteRepository.fermer(e.alerte);
                        ecritures.pollFirst();
                    }
                } catch (RuntimeException ex) {
                    signalerEchec(e, ex);
                    return ecrites;
                }
                ecrites++;
                if (basePanneSignalee) {
                    basePanneSignalee = false;
                    LOG.info("la base accepte de nouveau les alertes, " + ecritures.size() + " encore à écrire");
                }
            }
        } finally {
            verrouEcriture.unlock();
        }
        return ecrites;
    }

    private void enregistrerOuverture(Ecriture e) {
        Alerte ouverte = e.alerte;
        long id = alerteRepository.ouvrir(ouverte).id();
        ecritures.pollFirst();   // écrite : quoi qu'il arrive ensuite, ne pas l'insérer deux fois
        ReentrantLock verrou = verrou(ouverte.patientId() + "|" + ouverte.type().name());
        verrou.lock();
        try {
            Alerte courante = nonEnregistrees.remove(ouverte).avecId(id);
            if (courante.estActive()) {
                moteur.enregistrerId(ouverte, id);
            } else {
                ecritures.addFirst(new Ecriture(courante));   // terminée entre-temps : sa fin s'écrit juste après
            }
            publierAlerte(courante);
            // Sous le verrou : un second transfert attend, la dernière chambre gagne.
            if (!courante.chambre().equals(ouverte.chambre())) suivreTransfert(ouverte.patientId(), courante.chambre());
        } finally {
            verrou.unlock();
        }
    }

    /** Patient transféré pendant que son alerte attendait la base : le moteur et la ligne écrite prennent la nouvelle chambre. */
    private void suivreTransfert(String patientId, String chambre) {
        moteur.deplacerPatient(patientId, chambre);
        try {
            alerteRepository.deplacer(patientId, chambre);
        } catch (RuntimeException ex) {
            LOG.log(Level.SEVERE, "chambre d'une alerte non mise à jour en base : " + patientId, ex);
        }
    }

    private void signalerEchec(Ecriture e, RuntimeException ex) {
        if (!basePanneSignalee) {
            basePanneSignalee = true;
            LOG.log(Level.SEVERE, "écriture d'une alerte impossible en base, nouvel essai chaque seconde : " + e.alerte, ex);
        }
        if (++e.echecs % ECHECS_AVANT_REPORT == 0 && ecritures.size() > 1) {
            ecritures.pollFirst();
            ecritures.addLast(e);
            LOG.warning("alerte refusée " + e.echecs + " fois par la base, passée derrière les autres : " + e.alerte);
        }
    }

    /**
     * Alertes déjà affichées mais pas encore en base, dans leur état actuel : un écran qui s'ouvre pendant ce court
     * instant (ou pendant une panne) doit les voir aussi.
     */
    public List<Alerte> alertesNonEnregistrees() {
        return List.copyOf(nonEnregistrees.values());
    }

    /**
     * Dernière mesure reçue de chaque (patient, paramètre), en mémoire : un écran qui s'ouvre affiche tout de suite
     * la tension ou la température, sans attendre leur prochaine mesure (30 s, 1 min) ni interroger la base.
     */
    public java.util.List<Mesure> dernieresMesures() {
        return derniersSignaux.values().stream().map(DernierSignal::mesure).toList();
    }

    /**
     * Le patient est sorti (fin de séjour) : ses alertes en cours sont fermées à l'instant de la sortie, on n'attend
     * plus ses mesures (pas de SIGNAL_PERDU quand l'appareil est débranché) et ses dernières valeurs disparaissent
     * de l'écran. Si des mesures arrivent encore (appareil resté branché), elles sont traitées normalement :
     * l'administratif ne fait jamais taire une alarme physiologique.
     *
     * @return nombre d'alertes fermées
     */
    public int oublierPatient(String patientId, Instant sortie) {
        int fermees = 0;
        for (var t : com.medmon.modele.TypeParametre.values()) {
            String cle = patientId + "|" + t.name();
            ReentrantLock verrou = verrou(cle);
            verrou.lock();
            try {
                derniersSignaux.remove(cle);
                ordres.remove(cle);
            } finally {
                verrou.unlock();
            }
        }
        java.util.List<Alerte> alertes;
        // Toutes les clés du patient, dans un ordre fixe : pas d'interblocage avec consommer().
        java.util.List<ReentrantLock> verrous = new java.util.ArrayList<>();
        for (var t : com.medmon.modele.TypeParametre.values()) verrous.add(verrou(patientId + "|" + t.name()));
        verrous.forEach(ReentrantLock::lock);
        try {
            alertes = moteur.oublierPatient(patientId, sortie);
            for (Alerte a : alertes) {
                traiterFermeture(a);
                fermees++;
            }
        } finally {
            verrous.forEach(ReentrantLock::unlock);
        }
        demanderEcriture();
        return fermees;
    }

    /**
     * Change les seuils d'un patient (admission, réglage d'un médecin) et juge tout de suite ses dernières mesures avec
     * eux. Le moniteur et le SIH ont chacun leur connexion : une première tension peut arriver juste avant l'admission et
     * lever une alerte avec les seuils par défaut. Sans cela, l'alerte fausse resterait jusqu'à la tension suivante (30 s),
     * et une valeur anormale pour ce patient seulement attendrait autant. Rien n'est retenu en attendant l'admission :
     * une alerte réelle n'est ni retardée ni masquée (ADR 0017).
     */
    public void definirSeuilsPatient(String patientId, Map<com.medmon.modele.TypeParametre, com.medmon.modele.Seuil> seuils) {
        java.util.List<ReentrantLock> verrous = new java.util.ArrayList<>();
        for (var t : com.medmon.modele.TypeParametre.values()) verrous.add(verrou(patientId + "|" + t.name()));
        verrous.forEach(ReentrantLock::lock);
        try {
            var avant = moteur.seuilsPour(patientId);
            moteur.definirSeuilsPatient(patientId, seuils);
            for (var t : com.medmon.modele.TypeParametre.values()) {
                DernierSignal d = derniersSignaux.get(patientId + "|" + t.name());
                // Seuil inchangé : l'alerte garde ses délais. Signal perdu : la valeur est trop vieille pour juger.
                if (d == null || Objects.equals(avant.get(t), seuils.get(t)) || moteur.signalEstPerdu(patientId, t)) continue;
                ResultatEvaluation r = moteur.reevaluer(d.mesure(), Instant.now());
                r.alerteFermee().ifPresent(this::traiterFermeture);
                r.alerteOuverte().ifPresent(this::traiterOuverture);
            }
        } finally {
            verrous.forEach(ReentrantLock::unlock);
        }
        demanderEcriture();
    }

    /**
     * Le patient a changé de lit (transfert) : ses alertes en cours et ses dernières valeurs le suivent, sur les écrans
     * et en base.
     */
    public void deplacerPatient(String patientId, String chambre, String appareilId) {
        java.util.List<ReentrantLock> verrous = new java.util.ArrayList<>();
        for (var t : com.medmon.modele.TypeParametre.values()) verrous.add(verrou(patientId + "|" + t.name()));
        verrous.forEach(ReentrantLock::lock);
        try {
            for (var t : com.medmon.modele.TypeParametre.values()) {
                derniersSignaux.computeIfPresent(patientId + "|" + t.name(), (k, d) -> new DernierSignal(
                        new Mesure(appareilId == null ? d.mesure().appareilId() : appareilId, patientId, chambre, t,
                                d.mesure().valeur(), d.mesure().horodatage()), d.recueA()));
            }
            diffuseur.deplacerPatient(patientId, chambre, appareilId);
            for (Alerte a : moteur.deplacerPatient(patientId, chambre)) publierAlerte(a);
            for (Alerte a : nonEnregistrees.keySet()) {   // la base suivra à leur enregistrement
                if (!a.patientId().equals(patientId)) continue;
                Alerte deplacee = nonEnregistrees.computeIfPresent(a, (k, v) -> v.dansChambre(chambre));
                if (deplacee != null && deplacee.estActive()) publierAlerte(deplacee);
            }
            alerteRepository.deplacer(patientId, chambre);
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "chambre des alertes en cours non mise à jour en base : " + patientId, e);
        } finally {
            verrous.forEach(ReentrantLock::unlock);
        }
    }

    /** Écritures d'alertes pas encore faites (quelques millisecondes en temps normal). */
    public int alertesEnAttenteBase() {
        return ecritures.size();
    }

    /** Vrai si une alerte attend la base depuis plus que {@code delai} : base lente ou en panne. */
    public boolean ecritureEnRetard(Duration delai) {
        long maintenant = System.nanoTime();
        return ecritures.stream().anyMatch(e -> maintenant - e.depuisNanos > delai.toNanos());
    }

    private void publierAlerte(Alerte alerte) {
        try {
            diffuseur.publierAlerte(alerte);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "diffusion de l'alerte impossible : " + alerte, e);
        }
    }
}
