package com.medmon.admissions;

import com.medmon.modele.EntreeAudit;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.CodecAdmission;
import com.medmon.patients.ConsommateurAdmissions;
import com.medmon.patients.MotifSortie;
import com.medmon.patients.Sejour;
import com.medmon.persistance.SejourRepository;
import com.medmon.persistance.TraceRepository;
import com.medmon.reception.ControlesMesures;
import com.medmon.traitement.MoteurAlertes;
import com.medmon.traitement.PipelineTraitement;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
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
 *       appareil du lit attaché au patient (il ne pourra plus parler pour un autre), écrans prévenus. Si le lit était
 *       encore occupé par un séjour dont la sortie n'est jamais arrivée, ce séjour est clos d'office.</li>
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
    private final MoteurAlertes moteur;
    private final PipelineTraitement pipeline;
    private final ControlesMesures.Attaches attaches;
    private final TraceRepository traces;
    private final Clock horloge;
    private final ReentrantLock verrou = new ReentrantLock();

    private final Map<String, Sejour> parId = new ConcurrentHashMap<>();
    /** Séjour en cours de chaque patient (IPP). */
    private final Map<String, Sejour> parPatient = new ConcurrentHashMap<>();
    /** Patients sortis récemment, et quand. */
    private final Map<String, Instant> sortis = new ConcurrentHashMap<>();
    /** Recensements commencés, par unité : séjours vus depuis le début. */
    private final Map<String, Set<String>> recensements = new ConcurrentHashMap<>();
    /** Événements pour les écrans (« sejour », « sortie ») ; rien par défaut. */
    private volatile BiConsumer<String, String> publication = (nom, json) -> { };

    public RegistreSejours(SejourRepository depot, MoteurAlertes moteur, PipelineTraitement pipeline,
                           ControlesMesures.Attaches attaches, TraceRepository traces, Clock horloge) {
        this.depot = Objects.requireNonNull(depot, "depot");
        this.moteur = Objects.requireNonNull(moteur, "moteur");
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
            List<Sejour> enCours = depot.enCours();
            for (Sejour s : enCours) indexer(s);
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

    /** Admission, ou mise à jour d'un séjour en cours. @return false si le séjour était déjà clos. */
    public boolean admettre(Sejour s) {
        verrou.lock();
        try {
            Set<String> vus = recensements.get(s.unite());
            if (vus != null) vus.add(s.id());
            Sejour avant = parId.get(s.id());
            // Le lit est déjà occupé par un autre séjour : sa sortie s'est perdue.
            for (Sejour autre : List.copyOf(parId.values())) {
                if (!autre.id().equals(s.id()) && autre.unite().equals(s.unite()) && autre.chambre().equals(s.chambre())
                        && Objects.equals(autre.lit(), s.lit())) {
                    clore(autre, MotifSortie.SORTIE_NON_TRANSMISE, horloge.instant());
                }
            }
            try {
                if (!depot.enregistrer(s)) {
                    JOURNAL.log(System.Logger.Level.INFO, "Admission ignorée : séjour " + s.id() + " déjà clos");
                    return false;
                }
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
            publier("sejour", com.medmon.web.Json.sejour(s, moteur.seuilsPour(s.patient().ipp()), horloge.instant()));
            return true;
        } finally {
            verrou.unlock();
        }
    }

    private void indexer(Sejour s) {
        parId.put(s.id(), s);
        String ipp = s.patient().ipp();
        parPatient.put(ipp, s);
        sortis.remove(ipp);
        moteur.definirSeuilsPatient(ipp, seuilsDe(s));
        if (s.appareilId() != null) attacherLiberer(s.appareilId(), ipp, s.chambre());
    }

    private void attacherLiberer(String appareil, String ipp, String chambre) {
        if (attaches == null) return;
        if (chambre != null) attaches.attacher(appareil, ipp, chambre);
        else attaches.liberer(appareil, ipp);
    }

    /** Seuils du patient : ceux par défaut de la configuration, ajustés à sa pathologie. */
    public Map<TypeParametre, Seuil> seuilsDe(Sejour s) {
        return s.pathologieConnue().seuils(moteur.seuils());
    }

    /** Sortie transmise par le SIH. @return false si le séjour était inconnu ou déjà clos. */
    public boolean sortir(String sejourId, MotifSortie motif, Instant date) {
        verrou.lock();
        try {
            Sejour s = parId.get(sejourId);
            if (s == null) {
                // Inconnu en mémoire (poste redémarré entre-temps ?) : on clôt quand même en base si besoin.
                boolean clos = depot.cloturer(sejourId, date, motif);
                if (clos) noter("SORTIE", "séjour " + sejourId + " (" + motif + ")");
                return clos;
            }
            clore(s, motif, date);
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
            int clos = 0;
            for (Sejour s : List.copyOf(parId.values())) {
                if (s.unite().equals(unite) && !vus.contains(s.id())) {
                    clore(s, MotifSortie.SORTIE_NON_TRANSMISE, maintenant);
                    clos++;
                }
            }
            if (clos > 0) {
                int n = clos;
                JOURNAL.log(System.Logger.Level.WARNING, () -> "Recensement de l'unité " + unite + " : " + n
                        + " séjour(s) absent(s), clos (sortie non transmise)");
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
        return com.medmon.web.Json.tableau(enCours(),
                s -> com.medmon.web.Json.sejour(s, moteur.seuilsPour(s.patient().ipp()), maintenant));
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
