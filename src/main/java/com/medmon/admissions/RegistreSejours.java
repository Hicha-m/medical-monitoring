package com.medmon.admissions;

import com.medmon.modele.EntreeAudit;
import com.medmon.modele.Mesure;
import com.medmon.modele.ReglageSeuil;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.CodecAdmission;
import com.medmon.patients.ConsommateurAdmissions;
import com.medmon.patients.MotifSortie;
import com.medmon.patients.Mouvement;
import com.medmon.patients.Sejour;
import com.medmon.persistance.ReglageSeuilRepository;
import com.medmon.persistance.SejourRepository;
import com.medmon.persistance.TraceRepository;
import com.medmon.reception.ControlesMesures;
import com.medmon.traitement.MoteurAlertes;
import com.medmon.traitement.PipelineTraitement;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * Registre des séjours en cours du poste de surveillance (ADR 0017) : il applique les messages du SIH.
 * <ul>
 *   <li><b>Admission</b> : identité et séjour enregistrés, seuils d'alerte du patient calculés selon sa pathologie,
 *       appareil du lit attaché au patient (il ne pourra plus parler pour un autre), écrans prévenus. Si le lit est
 *       occupé par un autre patient, l'admission est <b>refusée</b> et mise en attente (ADR 0030, {@link AdmissionsRefusees}) :
 *       elle est appliquée dès que le lit se libère.</li>
 *   <li><b>Sortie</b> : séjour clos, alertes du patient fermées, on cesse d'attendre ses mesures (pas de fausse perte
 *       de signal quand l'appareil est débranché), appareil libéré, carte retirée des écrans.</li>
 *   <li><b>Recensement</b> : après une reconnexion, le SIH renvoie tous ses séjours en cours ; ceux que le poste croyait
 *       en cours et qui n'y sont plus sont clos (leur sortie s'était perdue).</li>
 * </ul>
 * Règle de sûreté : l'administratif ne fait jamais taire une alarme physiologique. Un appareil qui envoie des mesures
 * pour un patient inconnu (admission en retard, SIH en panne) est surveillé avec les seuils par défaut et apparaît
 * « non identifié » ; un patient sorti dont l'appareil parle encore est surveillé aussi.
 * Thread-safe (un verrou : les messages du SIH sont rares).
 */
public final class RegistreSejours implements ConsommateurAdmissions {
    private static final System.Logger JOURNAL = System.getLogger(RegistreSejours.class.getName());
    /** Un patient sorti n'est plus « attendu » pendant ce délai ; au-delà, il redevient un inconnu ordinaire. */
    static final Duration OUBLI_SORTIS = Duration.ofHours(24);

    private final SejourRepository depot;
    private final ReglageSeuilRepository depotReglages;
    private final MoteurAlertes moteur;
    private final PipelineTraitement pipeline;
    private final ControlesMesures.Attaches attaches;
    private final TraceRepository traces;
    private final Clock horloge;
    private final ReentrantLock verrou = new ReentrantLock();

    private final Map<String, Sejour> parId = new ConcurrentHashMap<>();
    /** Séjour en cours de chaque patient (IPP). */
    private final Map<String, Sejour> parPatient = new ConcurrentHashMap<>();
    /** Seuils réglés à la main, par séjour en cours (absent : pas encore lus en base). */
    private final Map<String, Map<TypeParametre, ReglageSeuil>> reglages = new ConcurrentHashMap<>();
    /** Seuils de la configuration, auxquels le service peut revenir. */
    private final Map<TypeParametre, Seuil> seuilsConfiguration;
    /** Seuils réglés pour tout le service (ADR 0027) ; null : pas encore lus en base. */
    private volatile Map<TypeParametre, ReglageSeuil> reglagesService;
    /** Patients sortis récemment, et quand. */
    private final Map<String, Instant> sortis = new ConcurrentHashMap<>();
    /** Recensements commencés, par unité : séjours vus depuis le début. */
    private final Map<String, Set<String>> recensements = new ConcurrentHashMap<>();
    /** Admissions et transferts refusés parce que le lit est occupé (ADR 0030). */
    private final AdmissionsRefusees refusees = new AdmissionsRefusees();
    /** Dernière place connue de chaque moniteur ; reste après la sortie du patient. */
    private final Map<String, PlaceMoniteur> moniteurs = new ConcurrentHashMap<>();
    /** Événements pour les écrans (« sejour », « sortie ») ; rien par défaut. */
    private volatile BiConsumer<String, String> publication = (nom, json) -> { };

    public RegistreSejours(SejourRepository depot, ReglageSeuilRepository depotReglages, MoteurAlertes moteur,
                           PipelineTraitement pipeline, ControlesMesures.Attaches attaches, TraceRepository traces, Clock horloge) {
        this.depot = Objects.requireNonNull(depot, "depot");
        this.depotReglages = Objects.requireNonNull(depotReglages, "depotReglages");
        this.moteur = Objects.requireNonNull(moteur, "moteur");
        this.seuilsConfiguration = moteur.seuils();
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.attaches = attaches;
        this.traces = traces;
        this.horloge = Objects.requireNonNull(horloge, "horloge");
    }

    public void definirPublication(BiConsumer<String, String> p) { this.publication = Objects.requireNonNull(p); }

    /** Au démarrage : les séjours en cours en base redeviennent suivis (seuils, attaches). */
    public int charger() {
        verrou.lock();
        try {
            chargerReglagesService();
            for (Mouvement m : depot.dernieresPlacesDesAppareils()) {
                moniteurs.put(m.appareilId(), new PlaceMoniteur(m.unite(), m.chambre(), m.lit(), horloge.instant()));
            }
            List<Sejour> enCours = depot.enCours();
            for (Sejour s : enCours) {
                indexer(s);
                depot.noterMouvement(s, horloge.instant());   // séjours d'avant la table des mouvements
            }
            return enCours.size();
        } finally {
            verrou.unlock();
        }
    }

    @Override
    public void recevoir(CodecAdmission.Message message) {
        switch (message) {
            case CodecAdmission.Admission a -> admettre(a.sejour());
            case CodecAdmission.Sortie s -> sortir(s.sejourId(), s.motif(), s.date());
            case CodecAdmission.Recensement r -> recenser(r.debut(), r.unite());
        }
    }

    /**
     * Admission, ou mise à jour d'un séjour en cours (transfert, moniteur remplacé).
     *
     * @return false si elle n'est pas appliquée : séjour déjà clos, ou lit occupé par un autre patient (refusée, en attente)
     */
    public boolean admettre(Sejour s) {
        verrou.lock();
        try {
            Set<String> vus = recensements.get(s.unite());
            if (vus != null) vus.add(s.id());
            if (chargerReglagesService()) appliquerSeuilsService();   // base revenue après une panne au démarrage
            Sejour occupant = occupant(s);
            if (occupant != null && occupant.patient().ipp().equals(s.patient().ipp())) {
                // Même patient, nouveau numéro de séjour : ce n'est pas un deuxième patient, l'ancien séjour est fini.
                clore(occupant, MotifSortie.SORTIE_NON_TRANSMISE, horloge.instant());
                occupant = null;
            }
            if (occupant != null) {
                refuser(s, occupant);
                return false;
            }
            Sejour avant = parId.get(s.id());
            boolean admis = appliquer(s);
            if (avant != null && !memeLit(avant, s)) reprendreRefusees();   // son ancien lit est libre
            return admis;
        } finally {
            verrou.unlock();
        }
    }

    /** Applique une admission dont le lit est libre. @return false si le séjour était déjà clos. */
    private boolean appliquer(Sejour s) {
        if (oublierRefusee(s.id()) != null) publierRefusees();
        Sejour avant = parId.get(s.id());
        try {
            if (!depot.enregistrer(s)) {
                JOURNAL.log(System.Logger.Level.INFO, "Admission ignorée : séjour " + s.id() + " déjà clos");
                return false;
            }
            depot.noterMouvement(s, horloge.instant());
        } catch (RuntimeException e) {
            // Base en panne : le patient est surveillé avec ses seuils quand même ; le prochain recensement
            // du SIH réécrira le séjour.
            JOURNAL.log(System.Logger.Level.ERROR, "admission non enregistrée en base (séjour " + s.id() + ")", e);
        }
        if (avant != null && avant.appareilId() != null && !avant.appareilId().equals(s.appareilId())) {
            attacherLiberer(avant.appareilId(), avant.patient().ipp(), null);   // appareil remplacé
        }
        indexer(s);
        if (avant == null) noter("ADMISSION", "séjour " + s.id() + ", chambre " + s.chambre() + ", " + s.pathologie());
        else if (!Objects.equals(avant.appareilId(), s.appareilId())) {
            noter("CHANGEMENT_APPAREIL", "séjour " + s.id() + " : " + avant.appareilId() + " → " + s.appareilId());
        }
        boolean transfere = avant != null && !memeLit(avant, s);
        if (transfere) noter("TRANSFERT", "séjour " + s.id() + " : " + place(avant) + " → " + place(s));
        publier("sejour", json(s, horloge.instant()));   // l'écran déplace la carte avant de recevoir ses alertes
        if (transfere) pipeline.deplacerPatient(s.patient().ipp(), s.chambre(), s.appareilId());
        return true;
    }

    static boolean memeLit(Sejour a, Sejour b) {
        return a.unite().equals(b.unite()) && a.chambre().equals(b.chambre()) && Objects.equals(a.lit(), b.lit());
    }

    // ------------------------------------------------------------------ lit déjà occupé (ADR 0030)

    /** Autre séjour en cours dans le lit demandé par {@code s}, ou null si le lit est libre. */
    private Sejour occupant(Sejour s) {
        Sejour avant = parId.get(s.id());
        for (Sejour autre : parId.values()) {
            if (autre.id().equals(s.id()) || !memeLit(autre, s)) continue;
            // Échange de lits : l'occupant attend justement le lit que ce patient quitte.
            AdmissionsRefusees.Refus attente = refusees.de(autre.id());
            if (avant != null && attente != null && memeLit(attente.sejour(), avant)) continue;
            return autre;
        }
        return null;
    }

    /**
     * Le lit est occupé : rien n'est enregistré, l'occupant n'est pas touché. L'admission attend et tous les écrans
     * l'affichent. Le moniteur annoncé par le SIH peut quand même parler pour ce patient : il est surveillé avec les
     * seuils par défaut, comme tout patient sans admission.
     */
    private void refuser(Sejour s, Sejour occupant) {
        if (!parId.containsKey(s.id()) && dejaClos(s.id())) {
            JOURNAL.log(System.Logger.Level.INFO, "Admission ignorée : séjour " + s.id() + " déjà clos");
            return;
        }
        AdmissionsRefusees.Refus avant = oublierRefusee(s.id());
        boolean nouveau = avant == null || !memeLit(avant.sejour(), s);
        // Pendant un recensement, l'occupant peut encore se révéler parti : on n'annonce qu'à la fin.
        boolean annoncer = nouveau && !recensements.containsKey(s.unite());
        refusees.ajouter(new AdmissionsRefusees.Refus(s, nouveau ? horloge.instant() : avant.depuis(),
                annoncer || !nouveau && avant.note()));
        if (attaches != null && s.appareilId() != null) attaches.tolerer(s.appareilId(), s.patient().ipp(), s.chambre());
        if (annoncer) {
            noterRefus(s, occupant);
            publierRefusees();
        }
    }

    private boolean dejaClos(String sejourId) {
        try {
            return depot.parId(sejourId).filter(x -> !x.enCours()).isPresent();
        } catch (RuntimeException e) {
            return false;   // base en panne : on garde l'admission en attente plutôt que de la perdre
        }
    }

    private void noterRefus(Sejour s, Sejour occupant) {
        noter("ADMISSION_REFUSEE", "séjour " + s.id() + " : " + place(s) + " occupé par le séjour " + occupant.id());
    }

    private AdmissionsRefusees.Refus oublierRefusee(String sejourId) {
        AdmissionsRefusees.Refus r = refusees.retirer(sejourId);
        if (r != null && attaches != null && r.sejour().appareilId() != null) {
            attaches.nePlusTolerer(r.sejour().appareilId(), r.sejour().patient().ipp(), r.sejour().chambre());
        }
        return r;
    }

    /** Un lit s'est peut-être libéré : applique les admissions en attente qui le peuvent, dans l'ordre d'arrivée. */
    private void reprendreRefusees() {
        boolean change;
        do {
            change = false;
            for (AdmissionsRefusees.Refus r : refusees.liste()) {
                if (refusees.de(r.sejour().id()) == null || occupant(r.sejour()) != null) continue;
                appliquer(r.sejour());
                change = true;
            }
        } while (change);
    }

    /** Le patient refusé ne viendra plus (sortie, absent du recensement) : on cesse de l'attendre. */
    private void abandonnerRefusee(String sejourId, Instant date) {
        AdmissionsRefusees.Refus r = oublierRefusee(sejourId);
        if (r == null) return;
        String ipp = r.sejour().patient().ipp();
        if (!parPatient.containsKey(ipp)) {
            sortis.put(ipp, date);
            pipeline.oublierPatient(ipp, date);
        }
        publierRefusees();
    }

    /**
     * Correction à la main (ADR 0030) : un soignant confirme que l'occupant est parti alors que le SIH ne l'a jamais dit.
     * Possible seulement si un autre patient attend ce lit : ce n'est pas un moyen de faire sortir n'importe qui.
     *
     * @return le séjour clos
     * @throws IllegalArgumentException séjour inconnu, ou personne n'attend ce lit
     */
    public Sejour libererLit(String sejourId) {
        verrou.lock();
        try {
            Sejour s = sejourId == null ? null : parId.get(sejourId);
            if (s == null) throw new IllegalArgumentException("ce séjour n'est plus en cours");
            if (refusees.liste().stream().noneMatch(r -> memeLit(r.sejour(), s) && !r.sejour().id().equals(s.id()))) {
                throw new IllegalArgumentException("aucun autre patient n'attend ce lit");
            }
            clore(s, MotifSortie.SORTIE_NON_TRANSMISE, horloge.instant());
            reprendreRefusees();
            return s;
        } finally {
            verrou.unlock();
        }
    }

    /** Admissions refusées et occupant actuel de chaque lit, pour /api/lits/refus et l'événement « lits ». */
    public String jsonRefusees() {
        verrou.lock();
        try {
            return com.medmon.web.Json.tableau(refusees.liste().stream()
                    .filter(r -> occupant(r.sejour()) != null).toList(), r -> {
                Sejour s = r.sejour(), o = occupant(s);
                return "{" + identite(s) + ",\"unite\":" + com.medmon.web.Json.texte(s.unite())
                        + ",\"chambre\":" + com.medmon.web.Json.texte(s.chambre()) + ",\"lit\":" + com.medmon.web.Json.texte(s.lit())
                        + ",\"transfert\":" + parId.containsKey(s.id()) + ",\"depuis\":" + com.medmon.web.Json.instant(r.depuis())
                        + ",\"occupant\":{" + identite(o) + "}}";
            });
        } finally {
            verrou.unlock();
        }
    }

    private static String identite(Sejour s) {
        return "\"sejour\":" + com.medmon.web.Json.texte(s.id()) + ",\"patientId\":" + com.medmon.web.Json.texte(s.patient().ipp())
                + ",\"patient\":" + com.medmon.web.Json.texte(s.patient().nomAffiche());
    }

    /** La liste a changé pendant un recensement : les écrans l'apprennent à la fin du dernier. */
    private boolean refuseesAPublier;

    private void publierRefusees() {
        if (recensements.isEmpty()) publier("lits", jsonRefusees());
        else refuseesAPublier = true;
    }

    /** Séjours en attente d'un lit occupé. */
    public List<Sejour> enAttenteDeLit() { return refusees.liste().stream().map(AdmissionsRefusees.Refus::sejour).toList(); }

    // ------------------------------------------------------------------ moniteurs connus

    /**
     * Où se trouve un moniteur.
     *
     * @param depuis début de l'affectation actuelle, vu par ce poste (son démarrage au plus tôt)
     */
    public record PlaceMoniteur(String unite, String chambre, String lit, Instant depuis) {}

    /** Moniteurs déjà affectés à un patient, présents ou non, et leur dernière place. */
    public Map<String, PlaceMoniteur> moniteurs() { return Map.copyOf(moniteurs); }

    private static String place(Sejour s) { return s.unite() + " chambre " + s.chambre() + " lit " + s.lit(); }

    private void indexer(Sejour s) {
        parId.put(s.id(), s);
        String ipp = s.patient().ipp();
        Sejour ancien = parPatient.put(ipp, s);
        if (s.appareilId() != null && (ancien == null || !ancien.id().equals(s.id()) || !s.appareilId().equals(ancien.appareilId())
                || !memeLit(ancien, s))) {
            moniteurs.put(s.appareilId(), new PlaceMoniteur(s.unite(), s.chambre(), s.lit(), horloge.instant()));
        }
        sortis.remove(ipp);
        chargerReglages(s);
        moteur.definirSeuilsPatient(ipp, seuilsDe(s));
        if (s.appareilId() != null) attacherLiberer(s.appareilId(), ipp, s.chambre());
    }

    private void attacherLiberer(String appareil, String ipp, String chambre) {
        if (attaches == null) return;
        if (chambre != null) attaches.attacher(appareil, ipp, chambre);
        else attaches.liberer(appareil, ipp);
    }

    /** Seuils du patient : ceux du service, ajustés à sa pathologie, puis réglés à la main par un médecin. */
    public Map<TypeParametre, Seuil> seuilsDe(Sejour s) {
        Map<TypeParametre, Seuil> r = new EnumMap<>(TypeParametre.class);
        r.putAll(seuilsPathologie(s));
        for (ReglageSeuil g : reglagesDe(s)) r.computeIfPresent(g.type(), (t, origine) -> g.seuil());
        return r;
    }

    private Map<TypeParametre, Seuil> seuilsPathologie(Sejour s) {
        return s.pathologieConnue().seuils(moteur.seuils());
    }

    /** Réglages faits à la main : en mémoire pendant le séjour, relus en base pour un séjour terminé. */
    private Collection<ReglageSeuil> reglagesDe(Sejour s) {
        var connus = reglages.get(s.id());
        if (connus != null) return connus.values();
        return s.enCours() ? List.of() : lireReglages(s).orElse(List.of());
    }

    private Optional<List<ReglageSeuil>> lireReglages(Sejour s) {
        try {
            return Optional.of(depotReglages.duSejour(s.id()));
        } catch (RuntimeException e) {
            JOURNAL.log(System.Logger.Level.ERROR, "seuils réglés illisibles en base (séjour " + s.id() + ")", e);
            return Optional.empty();
        }
    }

    /**
     * Lit une fois en base les réglages d'un séjour en cours. Base en panne : le patient est surveillé avec les seuils
     * de sa pathologie, et on relira au prochain message du SIH pour ce séjour.
     */
    private void chargerReglages(Sejour s) {
        if (reglages.containsKey(s.id())) return;
        lireReglages(s).ifPresent(lus -> {
            Map<TypeParametre, ReglageSeuil> parType = new ConcurrentHashMap<>();
            for (ReglageSeuil r : lus) parType.put(r.type(), r);
            reglages.put(s.id(), parType);
        });
    }

    /**
     * Règle à la main les seuils d'un paramètre (ADR 0025). Écrit en base d'abord : un réglage qui ne survivrait pas
     * à un redémarrage est refusé plutôt qu'appliqué. Vaut dès la prochaine mesure, sur tous les écrans.
     *
     * @throws IllegalArgumentException patient sans séjour, paramètre non surveillé ou seuils refusés
     */
    public void reglerSeuil(String ipp, Seuil seuil, String par) {
        verrou.lock();
        try {
            Sejour s = sejourReglable(ipp);
            Seuil origine = seuilsPathologie(s).get(seuil.type());
            if (origine == null) throw new IllegalArgumentException("paramètre non surveillé");
            ReglageSeuil.verifier(seuil, origine);
            ReglageSeuil r = new ReglageSeuil(s.id(), seuil, par, horloge.instant());
            depotReglages.enregistrer(r);
            chargerReglages(s);
            reglages.computeIfAbsent(s.id(), x -> new ConcurrentHashMap<>()).put(r.type(), r);
            appliquerSeuils(s);
        } finally {
            verrou.unlock();
        }
    }

    /** Revient aux seuils de la pathologie pour ce paramètre. @return false s'il n'était pas réglé à la main. */
    public boolean retablirSeuil(String ipp, TypeParametre type) {
        verrou.lock();
        try {
            Sejour s = sejourReglable(ipp);
            boolean retire = depotReglages.retirer(s.id(), type);
            var connus = reglages.get(s.id());
            if (connus != null) connus.remove(type);
            appliquerSeuils(s);
            return retire;
        } finally {
            verrou.unlock();
        }
    }

    // ------------------------------------------------------------------ seuils du service (ADR 0027)

    /**
     * Lit une fois en base les seuils du service et les donne au moteur. Base en panne : ceux de la configuration
     * restent en place et on relira à la prochaine admission.
     *
     * @return true si des réglages viennent d'être lus
     */
    private boolean chargerReglagesService() {
        if (reglagesService != null) return false;
        try {
            Map<TypeParametre, ReglageSeuil> lus = new EnumMap<>(TypeParametre.class);
            for (ReglageSeuil r : depotReglages.duSejour(ReglageSeuil.SERVICE)) lus.put(r.type(), r);
            reglagesService = lus;
        } catch (RuntimeException e) {
            JOURNAL.log(System.Logger.Level.ERROR, "seuils du service illisibles en base : ceux de la configuration s'appliquent", e);
            return false;
        }
        if (reglagesService.isEmpty()) return false;
        moteur.remplacerSeuils(seuilsService(reglagesService));
        return true;
    }

    private Map<TypeParametre, Seuil> seuilsService(Map<TypeParametre, ReglageSeuil> regles) {
        Map<TypeParametre, Seuil> r = new EnumMap<>(TypeParametre.class);
        r.putAll(seuilsConfiguration);
        regles.values().forEach(g -> r.computeIfPresent(g.type(), (t, origine) -> g.seuil()));
        return r;
    }

    /**
     * Règle un seuil pour tout le service. Les seuils propres à une pathologie et les réglages faits pour un patient
     * restent prioritaires. Revenir à la valeur de la configuration efface le réglage. Écrit en base d'abord, comme
     * {@link #reglerSeuil}.
     *
     * @throws IllegalArgumentException paramètre non surveillé ou seuils refusés
     */
    public void reglerSeuilService(Seuil seuil, String par) {
        verrou.lock();
        try {
            Seuil origine = verifierService(seuil);
            chargerReglagesService();
            if (reglagesService == null) throw new com.medmon.persistance.PersistanceException("seuils du service illisibles", null);
            Map<TypeParametre, ReglageSeuil> suite = new EnumMap<>(TypeParametre.class);
            suite.putAll(reglagesService);
            if (seuil.equals(origine)) {
                depotReglages.retirer(ReglageSeuil.SERVICE, seuil.type());
                suite.remove(seuil.type());
            } else {
                ReglageSeuil r = new ReglageSeuil(ReglageSeuil.SERVICE, seuil, par, horloge.instant());
                depotReglages.enregistrer(r);
                suite.put(r.type(), r);
            }
            reglagesService = suite;
            moteur.remplacerSeuils(seuilsService(suite));
            appliquerSeuilsService();
        } finally {
            verrou.unlock();
        }
    }

    private Seuil verifierService(Seuil seuil) {
        Seuil origine = seuilsConfiguration.get(seuil.type());
        if (origine == null) throw new IllegalArgumentException("paramètre non surveillé");
        ReglageSeuil.verifier(seuil, origine);
        return origine;
    }

    /** Un seul événement pour tout le service : à 1 000 patients, un par séjour ferait plusieurs Mo par écran. */
    private void appliquerSeuilsService() {
        for (Sejour s : parId.values()) moteur.definirSeuilsPatient(s.patient().ipp(), seuilsDe(s));
        publier("seuils", jsonSeuilsService());
    }

    /** Seuils du service, valeurs de la configuration et auteurs des réglages, pour /api/seuils/service. */
    public String jsonSeuilsService() {
        var regles = reglagesService;
        return com.medmon.web.Json.seuilsService(moteur.seuils(), seuilsConfiguration, regles == null ? List.of() : regles.values());
    }

    /**
     * Ce que changerait un seuil du service, sans rien enregistrer.
     *
     * @param patients       patients surveillés, admis ou non identifiés
     * @param touches        patients dont le seuil change
     * @param parMaladie     patients qui gardent le seuil de leur pathologie
     * @param parReglage     patients qui gardent un seuil réglé pour eux
     * @param horsPlageAvant patients dont la dernière valeur est hors plage aujourd'hui
     * @param horsPlageApres patients dont la dernière valeur serait hors plage
     */
    public record EffetService(int patients, int touches, int parMaladie, int parReglage, int horsPlageAvant, int horsPlageApres) {}

    /** @throws IllegalArgumentException paramètre non surveillé ou seuils refusés */
    public EffetService effetSeuilService(Seuil seuil) {
        verifierService(seuil);
        TypeParametre type = seuil.type();
        Map<String, Double> valeurs = new HashMap<>();
        Set<String> patients = new java.util.HashSet<>(parPatient.keySet());
        for (Mesure m : pipeline.dernieresMesures()) {
            // Sans séjour mais avec des mesures : patient non identifié, surveillé avec les seuils du service.
            if (signalAttendu(m.patientId())) patients.add(m.patientId());
            if (m.type() == type) valeurs.put(m.patientId(), m.valeur());
        }
        Map<TypeParametre, Seuil> essai = new EnumMap<>(TypeParametre.class);
        essai.putAll(moteur.seuils());
        essai.put(type, seuil);
        int touches = 0, parMaladie = 0, parReglage = 0, avant = 0, apres = 0;
        for (String ipp : patients) {
            Sejour s = parPatient.get(ipp);
            Seuil actuel = moteur.seuilsPour(ipp).get(type);
            boolean regle = s != null && reglagesDe(s).stream().anyMatch(r -> r.type() == type);
            Seuil futur = regle ? actuel : s == null ? seuil : s.pathologieConnue().seuils(essai).get(type);
            if (!futur.equals(actuel)) touches++;
            else if (regle) parReglage++;
            else if (!futur.equals(seuil)) parMaladie++;
            Double v = valeurs.get(ipp);
            if (v != null && actuel.estHorsPlage(v)) avant++;
            if (v != null && futur.estHorsPlage(v)) apres++;
        }
        return new EffetService(patients.size(), touches, parMaladie, parReglage, avant, apres);
    }

    private Sejour sejourReglable(String ipp) {
        Sejour s = ipp == null ? null : parPatient.get(ipp);
        if (s == null) throw new IllegalArgumentException("ce patient n'a pas de séjour en cours");
        return s;
    }

    private void appliquerSeuils(Sejour s) {
        moteur.definirSeuilsPatient(s.patient().ipp(), seuilsDe(s));
        publier("sejour", json(s, horloge.instant()));
    }

    /** Sortie transmise par le SIH. @return false si le séjour était inconnu ou déjà clos. */
    public boolean sortir(String sejourId, MotifSortie motif, Instant date) {
        verrou.lock();
        try {
            Sejour s = parId.get(sejourId);
            abandonnerRefusee(sejourId, date);
            if (s == null) {
                // Inconnu en mémoire (poste redémarré entre-temps ?) : on clôt quand même en base si besoin.
                boolean clos = depot.cloturer(sejourId, date, motif);
                if (clos) noter("SORTIE", "séjour " + sejourId + " (" + motif + ")");
                return clos;
            }
            clore(s, motif, date);
            reprendreRefusees();
            return true;
        } finally {
            verrou.unlock();
        }
    }

    private void clore(Sejour s, MotifSortie motif, Instant date) {
        try {
            depot.cloturer(s.id(), date, motif);
        } catch (RuntimeException e) {
            JOURNAL.log(System.Logger.Level.ERROR, "sortie non enregistrée en base (séjour " + s.id() + ")", e);
        }
        parId.remove(s.id());
        reglages.remove(s.id());
        if (oublierRefusee(s.id()) != null) publierRefusees();   // il attendait lui-même un autre lit
        String ipp = s.patient().ipp();
        parPatient.remove(ipp, s);
        if (!parPatient.containsKey(ipp)) {
            sortis.put(ipp, date);
            pipeline.oublierPatient(ipp, date);   // ferme ses alertes, retire ses seuils propres
        }
        if (s.appareilId() != null) attacherLiberer(s.appareilId(), ipp, null);
        noter("SORTIE", "séjour " + s.id() + ", chambre " + s.chambre() + " (" + motif + ")");
        publier("sortie", "{\"sejour\":" + com.medmon.web.Json.texte(s.id())
                + ",\"patientId\":" + com.medmon.web.Json.texte(ipp)
                + ",\"chambre\":" + com.medmon.web.Json.texte(s.chambre())
                + ",\"motif\":" + com.medmon.web.Json.texte(motif.name())
                + ",\"motifLibelle\":" + com.medmon.web.Json.texte(motif.libelle())
                + ",\"date\":" + com.medmon.web.Json.instant(date) + "}");
    }

    private void recenser(boolean debut, String unite) {
        verrou.lock();
        try {
            if (debut) {
                recensements.put(unite, ConcurrentHashMap.newKeySet());
                return;
            }
            Set<String> vus = recensements.remove(unite);
            if (vus == null) return;   // fin sans début (message perdu) : on ne déduit rien
            Instant maintenant = horloge.instant();
            boolean attente = !refusees.vide();
            for (Sejour s : enAttenteDeLit()) if (s.unite().equals(unite) && !vus.contains(s.id())) abandonnerRefusee(s.id(), maintenant);
            int clos = 0;
            for (Sejour s : List.copyOf(parId.values())) {
                // Absent d'ici mais annoncé dans un autre service dont le lit est encore occupé : il n'est pas parti.
                if (s.unite().equals(unite) && !vus.contains(s.id()) && refusees.de(s.id()) == null) {
                    clore(s, MotifSortie.SORTIE_NON_TRANSMISE, maintenant);
                    clos++;
                }
            }
            if (clos > 0) {
                int n = clos;
                JOURNAL.log(System.Logger.Level.WARNING, () -> "Recensement de l'unité " + unite + " : " + n
                        + " séjour(s) absent(s), clos (sortie non transmise)");
            }
            if (attente) {
                reprendreRefusees();
                // Le SIH confirme les deux patients dans le même lit : cette fois le conflit est réel.
                for (AdmissionsRefusees.Refus r : refusees.liste()) {
                    if (r.note() || !r.sejour().unite().equals(unite)) continue;
                    noterRefus(r.sejour(), occupant(r.sejour()));
                    refusees.ajouter(new AdmissionsRefusees.Refus(r.sejour(), r.depuis(), true));
                }
            }
            if (attente || refuseesAPublier) {
                refuseesAPublier = false;
                publierRefusees();
            }
        } finally {
            verrou.unlock();
        }
    }

    /**
     * Attend-on des mesures de ce patient ? Oui s'il a un séjour en cours ou s'il est inconnu (il est peut-être
     * branché sans que l'admission soit arrivée) ; non s'il est sorti depuis moins de 24 h.
     */
    public boolean signalAttendu(String ipp) {
        if (parPatient.containsKey(ipp)) return true;
        Instant sortie = sortis.get(ipp);
        if (sortie == null) return true;
        if (Duration.between(sortie, horloge.instant()).compareTo(OUBLI_SORTIS) > 0) {
            sortis.remove(ipp, sortie);
            return true;
        }
        return false;
    }

    public Optional<Sejour> sejourDe(String ipp) { return Optional.ofNullable(parPatient.get(ipp)); }

    /** Séjours en cours triés par chambre puis lit. */
    public List<Sejour> enCours() {
        List<Sejour> l = new ArrayList<>(parId.values());
        l.sort(Comparator.comparing(Sejour::chambre).thenComparing(s -> s.lit() == null ? "" : s.lit()));
        return l;
    }

    /** JSON de tous les séjours en cours (identité + seuils), pour /api/sejours. */
    public String json() {
        Instant maintenant = horloge.instant();
        return com.medmon.web.Json.tableau(enCours(), s -> json(s, maintenant));
    }

    private String json(Sejour s, Instant maintenant) {
        return com.medmon.web.Json.sejour(s, moteur.seuilsPour(s.patient().ipp()), seuilsPathologie(s), reglagesDe(s), maintenant);
    }

    private void publier(String nom, String json) {
        try {
            publication.accept(nom, json);
        } catch (RuntimeException e) {
            JOURNAL.log(System.Logger.Level.WARNING, "diffusion d'un événement de séjour impossible", e);
        }
    }

    private void noter(String action, String detail) {
        if (traces == null) return;
        try {
            traces.noter(new EntreeAudit(horloge.instant(), "SIH", action, detail, null));
        } catch (RuntimeException e) {
            JOURNAL.log(System.Logger.Level.WARNING, "journal d'audit indisponible : " + action + " " + detail);
        }
    }
}
