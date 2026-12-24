package com.medmon.simulateur;

import com.medmon.modele.TypeParametre;
import com.medmon.patients.CodecAdmission;
import com.medmon.patients.GenerateurPatients;
import com.medmon.patients.MotifSortie;
import com.medmon.patients.Sejour;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * L'hôpital simulé (ADR 0017) : une unité dont chaque lit a son moniteur ({@link AppareilSimule}). Il joue la vie des
 * séjours, et prévient le poste par le système d'information (SIH, {@link LiaisonSih}) comme un vrai hôpital :
 * <ol>
 *   <li><b>Admission</b> : un patient est généré ({@link GenerateurPatients}), le SIH envoie son admission, puis le
 *       moniteur du lit est branché avec la physiologie de sa pathologie ({@link PhysiologiePatient}).</li>
 *   <li><b>Séjour</b> : les constantes s'améliorent avec le traitement ; épisodes et pannes d'appareils au hasard
 *       (capteur débranché, appareil qui redémarre).</li>
 *   <li><b>Fin</b> : à la sortie prévue (traitement fini) le moniteur est débranché puis la sortie est envoyée. Une
 *       partie des séjours se termine autrement, tirée à l'admission selon la pathologie : aggravation et transfert
 *       en réanimation, décès (les constantes se dégradent d'abord, le poste doit sonner), sortie contre avis.</li>
 *   <li><b>Lit vide</b> le temps du ménage, puis nouvelle admission.</li>
 * </ol>
 * Les durées de séjour sont réelles (des jours) ; {@code acceleration} les raccourcit pour une démonstration
 * (1440 : un jour dure une minute). Les dégradations avant décès ou transfert durent, elles, des minutes réelles :
 * le poste doit les voir comme en vrai.
 * Thread-safe : un verrou protège les lits (la liaison SIH lit un instantané à chaque reconnexion).
 */
public final class HopitalSimule implements AutoCloseable {
    private static final Logger JOURNAL = Logger.getLogger(HopitalSimule.class.getName());

    /**
     * @param acceleration    facteur appliqué aux durées de séjour et de ménage (1 = temps réel)
     * @param tauxOccupation  part des lits occupés au démarrage (les autres reçoivent leur patient plus tard)
     * @param pannesParJour   incidents d'appareil par lit et par jour réel (capteur débranché, redémarrage)
     */
    public record Reglages(String unite, long graine, double acceleration, double tauxOccupation,
                           Duration menageMin, Duration menageMax, double pannesParJour, double probabiliteAnomalie) {
        public Reglages {
            Objects.requireNonNull(unite, "unite");
            if (acceleration <= 0) throw new IllegalArgumentException("acceleration doit être > 0");
            if (tauxOccupation < 0 || tauxOccupation > 1) throw new IllegalArgumentException("tauxOccupation hors de [0, 1]");
            if (menageMax.compareTo(menageMin) < 0) throw new IllegalArgumentException("menageMax < menageMin");
            if (pannesParJour < 0) throw new IllegalArgumentException("pannesParJour < 0");
        }
    }

    /** Un lit, son moniteur, et le séjour en cours (null : lit vide). */
    public static final class Lit {
        final AppareilSimule appareil;
        Sejour sejour;
        GenerateurPatients.Admission admission;
        PhysiologiePatient physiologie;
        /** Lit vide : prochaine admission. Lit occupé : fin du séjour (sortie prévue ou issue). */
        Instant prochain;
        /** Début de la dégradation (décès, réanimation), ou null. */
        Instant debutDegradation;
        int phaseDegradation;

        Lit(AppareilSimule appareil) { this.appareil = appareil; }

        public AppareilSimule appareil() { return appareil; }

        public Optional<Sejour> sejour() { return Optional.ofNullable(sejour); }
    }

    /** Durées réelles des dégradations : 8 min de détresse puis 4 min jusqu'au décès ; 20 min avant la réanimation. */
    static final Duration DETRESSE = Duration.ofMinutes(8);
    static final Duration AGONIE = Duration.ofMinutes(4);
    static final Duration AVANT_REANIMATION = Duration.ofMinutes(20);

    private final Reglages reglages;
    private final List<Lit> lits = new ArrayList<>();
    private final Map<TypeParametre, Duration> periodes;
    private final Clock horloge;
    private final Random aleatoire;
    private final GenerateurPatients generateur;
    private final ReentrantLock verrou = new ReentrantLock();
    /** Sorties envoyées récemment, renvoyées à chaque reconnexion du SIH (le poste les ignore s'il les a déjà). */
    private final Deque<String> sortiesRecentes = new ArrayDeque<>();
    private final String prefixeSejour;
    /** Probabilité d'épisode spontané par mesure, avant l'instabilité de la pathologie ; réglable en direct (régie). */
    private volatile double probabiliteAnomalie;
    /** IPP des patients décédés pendant cette simulation. */
    private final java.util.Set<String> decedes = new java.util.HashSet<>();
    private volatile Consumer<String> sih = ligne -> { };
    private ScheduledExecutorService tache;

    public HopitalSimule(Reglages reglages, List<AppareilSimule> appareils, Map<TypeParametre, Duration> periodes,
                         Clock horloge) {
        this.reglages = Objects.requireNonNull(reglages, "reglages");
        this.periodes = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(periodes));   // ordre d'envoi gardé
        this.horloge = Objects.requireNonNull(horloge, "horloge");
        this.probabiliteAnomalie = reglages.probabiliteAnomalie();
        long graine = reglages.graine() == 0 ? System.nanoTime() : reglages.graine();
        this.aleatoire = new Random(graine);
        this.generateur = new GenerateurPatients(graine);
        // Numéros de séjour uniques d'un lancement à l'autre : la seconde de démarrage en base 36.
        this.prefixeSejour = "S" + Long.toString(horloge.instant().getEpochSecond(), 36).toUpperCase(java.util.Locale.ROOT);
        for (AppareilSimule a : appareils) {
            a.mettreEnVeille();
            lits.add(new Lit(a));
        }
    }

    /** Où envoyer les messages du SIH (la liaison TLS vers le poste). */
    public void relierSih(Consumer<String> envoi) { this.sih = Objects.requireNonNull(envoi); }

    public Reglages reglages() { return reglages; }

    /** Remplit l'unité (taux d'occupation, séjours déjà commencés) puis fait vivre les lits chaque seconde. */
    public void demarrer() {
        remplir();
        tache = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("hopital-simule").daemon(true).factory());
        tache.scheduleAtFixedRate(() -> {
            try {
                tic();
            } catch (RuntimeException e) {
                JOURNAL.log(java.util.logging.Level.WARNING, "hôpital simulé : tour en échec", e);
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    /** État de départ : la plupart des lits occupés par des patients arrivés depuis un moment. */
    void remplir() {
        verrou.lock();
        try {
            Instant maintenant = horloge.instant();
            for (Lit lit : lits) {
                if (aleatoire.nextDouble() < reglages.tauxOccupation()) {
                    admettre(lit, maintenant, aleatoire.nextDouble() * 0.85);
                } else {
                    lit.prochain = maintenant.plus(echelle(menage()).multipliedBy(aleatoire.nextInt(100) + 1).dividedBy(100));
                }
            }
        } finally {
            verrou.unlock();
        }
    }

    /** Un tour : fins de séjour, admissions, évolution des constantes, dégradations, pannes. */
    public void tic() {
        verrou.lock();
        try {
            Instant maintenant = horloge.instant();
            for (Lit lit : lits) {
                if (lit.sejour == null) {
                    if (!maintenant.isBefore(lit.prochain)) admettre(lit, maintenant, 0);
                    continue;
                }
                MotifSortie issue = lit.admission.issue();
                boolean degradation = issue == MotifSortie.DECES || issue == MotifSortie.TRANSFERT_REANIMATION;
                if (degradation && lit.debutDegradation == null && !maintenant.isBefore(lit.prochain)) {
                    commencerDegradation(lit, maintenant);
                    continue;
                }
                if (lit.debutDegradation != null) {
                    poursuivreDegradation(lit, maintenant);
                    continue;
                }
                if (!maintenant.isBefore(lit.prochain)) {
                    sortir(lit, issue, maintenant);
                    continue;
                }
                double progression = (double) Duration.between(lit.sejour.admission(), maintenant).toMillis()
                        / Math.max(1, Duration.between(lit.sejour.admission(), lit.sejour.sortiePrevue()).toMillis());
                lit.physiologie.evoluer(progression);
                panneAuHasard(lit);
            }
        } finally {
            verrou.unlock();
        }
    }

    /**
     * Admission dans un lit vide. {@code dejaEcoule} : part du séjour déjà passée (au démarrage, l'unité n'est pas
     * remplie de patients arrivés à la même seconde).
     */
    private void admettre(Lit lit, Instant maintenant, double dejaEcoule) {
        var ad = generateur.suivante(maintenant.atZone(ZoneId.systemDefault()).toLocalDate(), this::peutRevenir);
        Duration duree = echelle(Duration.ofSeconds((long) (ad.dureeJours() * 86_400)));
        Instant admission = maintenant.minus(duree.multipliedBy((long) (dejaEcoule * 1000)).dividedBy(1000));
        Instant sortiePrevue = admission.plus(duree);
        AppareilSimule a = lit.appareil;
        Sejour s = new Sejour(prefixeSejour + "-" + ad.numero(), ad.patient(), reglages.unite(), a.chambre(), "A",
                a.appareilId(), ad.pathologie().name(), ad.motif(), ad.medecin(), ad.modeEntree(), admission,
                sortiePrevue, null, null);
        lit.sejour = s;
        lit.admission = ad;
        lit.debutDegradation = null;
        lit.phaseDegradation = 0;
        // Fin du séjour : sortie prévue, ou moment de l'issue (aggravation, sortie contre avis) ; jamais dans le passé.
        Instant fin = admission.plus(Duration.ofMillis((long) (duree.toMillis() * ad.momentIssue())));
        lit.prochain = fin.isBefore(maintenant) ? maintenant.plus(Duration.ofMinutes(1)) : fin;
        lit.physiologie = new PhysiologiePatient(ad.pathologie(), periodes, new Random(aleatoire.nextLong()),
                probabiliteAnomalie);
        lit.physiologie.evoluer(dejaEcoule);
        // Le SIH d'abord, puis le moniteur : le poste sait qui est branché avant la première mesure.
        sih.accept(CodecAdmission.admission(s));
        a.brancher(s.patient().ipp(), lit.physiologie.voies());
        a.rythmeIrregulier(ad.pathologie() == com.medmon.patients.Pathologie.FIBRILLATION_ATRIALE);
        JOURNAL.info(() -> String.format("Admission chambre %s : %s, %s (séjour %s, fin prévue %s)", a.chambre(),
                s.patient().nomAffiche(), ad.motif(), s.id(), ad.issue()));
    }

    /**
     * Un patient encore hospitalisé ou décédé ne peut pas être réadmis : deux moniteurs parleraient pour la même
     * personne. (Trouvé par le validateur FHIR : 10 patients sur 170 occupaient deux lits.)
     */
    private boolean peutRevenir(com.medmon.patients.Patient p) {
        if (decedes.contains(p.ipp())) return false;
        for (Lit l : lits) if (l.sejour != null && l.sejour.patient().ipp().equals(p.ipp())) return false;
        return true;
    }

    private void sortir(Lit lit, MotifSortie motif, Instant maintenant) {
        Sejour s = lit.sejour;
        if (motif == MotifSortie.DECES) decedes.add(s.patient().ipp());
        // Le moniteur d'abord (débranché), puis la sortie : pas de mesure orpheline après la sortie.
        lit.appareil.mettreEnVeille();
        lit.sejour = null;
        lit.admission = null;
        lit.debutDegradation = null;
        lit.prochain = maintenant.plus(echelle(menage()));
        String ligne = CodecAdmission.sortie(s.id(), motif, maintenant);
        if (motif != MotifSortie.SORTIE_NON_TRANSMISE) {   // sinon : le patient part, le SIH oublie de le dire (ADR 0030)
            sortiesRecentes.addLast(ligne);
            while (sortiesRecentes.size() > 500) sortiesRecentes.removeFirst();
            sih.accept(ligne);
        }
        JOURNAL.info(() -> String.format("Sortie chambre %s : %s (%s)", s.chambre(), s.patient().nomAffiche(), motif.libelle()));
    }

    /** Détresse (FC et FR qui montent, SpO2 et tension qui baissent) : le poste doit sonner, en vrai, avant l'issue. */
    private void commencerDegradation(Lit lit, Instant maintenant) {
        lit.debutDegradation = maintenant;
        lit.phaseDegradation = 1;
        long t = Duration.ofMinutes(5).toMillis();
        piloter(lit, TypeParametre.FREQUENCE_CARDIAQUE, 132, t);
        piloter(lit, TypeParametre.SATURATION_OXYGENE, 84, t);
        piloter(lit, TypeParametre.FREQUENCE_RESPIRATOIRE, 30, t);
        piloter(lit, TypeParametre.PRESSION_SYSTOLIQUE, 84, t);
        JOURNAL.info(() -> "Chambre " + lit.appareil.chambre() + " : aggravation (" + lit.admission.issue().libelle() + ")");
    }

    private void poursuivreDegradation(Lit lit, Instant maintenant) {
        Duration ecoule = Duration.between(lit.debutDegradation, maintenant);
        if (lit.admission.issue() == MotifSortie.TRANSFERT_REANIMATION) {
            if (ecoule.compareTo(AVANT_REANIMATION) >= 0) sortir(lit, MotifSortie.TRANSFERT_REANIMATION, maintenant);
            return;
        }
        if (lit.phaseDegradation == 1 && ecoule.compareTo(DETRESSE) >= 0) {
            lit.phaseDegradation = 2;
            long t = AGONIE.toMillis() / 2;
            piloter(lit, TypeParametre.FREQUENCE_CARDIAQUE, 0, t);
            piloter(lit, TypeParametre.SATURATION_OXYGENE, 50, t);
            piloter(lit, TypeParametre.FREQUENCE_RESPIRATOIRE, 0, t);
            piloter(lit, TypeParametre.PRESSION_SYSTOLIQUE, 30, t);
        } else if (ecoule.compareTo(DETRESSE.plus(AGONIE)) >= 0) {
            sortir(lit, MotifSortie.DECES, maintenant);
        }
    }

    private static void piloter(Lit lit, TypeParametre type, double cible, long transitionMs) {
        lit.appareil.pilote(type).ifPresent(p -> p.fixer(cible, transitionMs));
    }

    /**
     * Pannes d'appareil au hasard (temps réel, pas accéléré) : capteur débranché quelques minutes (patient qui bouge,
     * l'infirmière rebranche) ou appareil qui redémarre (connexion coupée une à deux minutes). Le poste doit lever une
     * perte de signal, puis la fermer seul au retour des mesures.
     */
    private void panneAuHasard(Lit lit) {
        if (reglages.pannesParJour() <= 0 || aleatoire.nextDouble() >= reglages.pannesParJour() / 86_400) return;
        AppareilSimule a = lit.appareil;
        if (aleatoire.nextDouble() < 0.7) {
            List<TypeParametre> types = a.voies().stream().map(v -> v.generateur().type())
                    .filter(t -> t == TypeParametre.FREQUENCE_CARDIAQUE || t == TypeParametre.SATURATION_OXYGENE).toList();
            if (types.isEmpty()) return;
            TypeParametre t = types.get(aleatoire.nextInt(types.size()));
            long duree = 120_000 + aleatoire.nextInt(360_000);
            a.couper(t, true);
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(duree);
                } catch (InterruptedException e) {
                    return;
                }
                a.couper(t, false);
            });
            JOURNAL.info(() -> "Panne : capteur " + t + " débranché chambre " + a.chambre() + " pendant " + duree / 1000 + " s");
        } else {
            Duration coupure = Duration.ofSeconds(45 + aleatoire.nextInt(75));
            a.couperReseau(coupure);
            JOURNAL.info(() -> "Panne : moniteur de la chambre " + a.chambre() + " redémarre (" + coupure.toSeconds() + " s)");
        }
    }

    public double probabiliteAnomalie() { return probabiliteAnomalie; }

    /**
     * Fréquence des épisodes spontanés de toute l'unité : patients présents et à venir. Chaque pathologie garde son
     * instabilité relative. Sert à calmer l'unité pendant une démonstration, sans toucher au réglage par défaut.
     */
    public void definirProbabiliteAnomalie(double p) {
        if (!(p >= 0 && p <= 1)) throw new IllegalArgumentException("probabilité attendue entre 0 et 1");
        verrou.lock();
        try {
            probabiliteAnomalie = p;
            for (Lit lit : lits) {
                if (lit.sejour == null) continue;
                double duPatient = Math.min(1, p * lit.physiologie.pathologie().instabilite());
                lit.physiologie.voies().forEach(v -> v.generateur().definirProbabiliteAnomalie(duPatient));
            }
        } finally {
            verrou.unlock();
        }
    }

    /**
     * Sortie demandée par la régie (démonstration) : tout de suite, avec ce motif. {@code SORTIE_NON_TRANSMISE} : le lit se
     * vide sans que le poste soit prévenu, et l'admission suivante y sera refusée.
     */
    public boolean faireSortir(String appareilId, MotifSortie motif) {
        verrou.lock();
        try {
            for (Lit lit : lits) {
                if (lit.appareil.appareilId().equals(appareilId) && lit.sejour != null) {
                    sortir(lit, motif, horloge.instant());
                    return true;
                }
            }
            return false;
        } finally {
            verrou.unlock();
        }
    }

    /**
     * Transfert vers un lit vide (régie) : le SIH annonce la nouvelle place, puis le moniteur du nouveau lit prend le
     * relais avec la même physiologie. Le séjour, son historique et ses alertes en cours suivent le patient.
     */
    public boolean transferer(String deAppareil, String versAppareil) {
        verrou.lock();
        try {
            Lit de = null, vers = null;
            for (Lit l : lits) {
                if (l.appareil.appareilId().equals(deAppareil)) de = l;
                if (l.appareil.appareilId().equals(versAppareil)) vers = l;
            }
            if (de == null || vers == null || de.sejour == null || vers.sejour != null) return false;
            Sejour s = de.sejour.vers(reglages.unite(), vers.appareil.chambre(), "A", versAppareil);
            de.appareil.mettreEnVeille();
            vers.sejour = s;
            vers.admission = de.admission;
            vers.physiologie = de.physiologie;
            vers.prochain = de.prochain;
            vers.debutDegradation = de.debutDegradation;
            vers.phaseDegradation = de.phaseDegradation;
            de.sejour = null;
            de.admission = null;
            de.debutDegradation = null;
            de.prochain = horloge.instant().plus(echelle(menage()));
            sih.accept(CodecAdmission.admission(s));
            vers.appareil.brancher(s.patient().ipp(), vers.physiologie.voies());
            vers.appareil.rythmeIrregulier(vers.physiologie.pathologie() == com.medmon.patients.Pathologie.FIBRILLATION_ATRIALE);
            JOURNAL.info(() -> "Transfert de " + s.patient().nomAffiche() + " : " + deAppareil + " → " + versAppareil);
            return true;
        } finally {
            verrou.unlock();
        }
    }

    /** Admission immédiate dans un lit vide (régie). */
    public boolean admettreMaintenant(String appareilId) {
        verrou.lock();
        try {
            for (Lit lit : lits) {
                if (lit.appareil.appareilId().equals(appareilId) && lit.sejour == null) {
                    admettre(lit, horloge.instant(), 0);
                    return true;
                }
            }
            return false;
        } finally {
            verrou.unlock();
        }
    }

    /**
     * Ce que le SIH renvoie à chaque (re)connexion : les sorties récentes (au cas où le poste ne les aurait pas
     * reçues), puis le recensement complet des séjours en cours, encadré.
     */
    public List<String> etatPourReconnexion() {
        verrou.lock();
        try {
            List<String> l = new ArrayList<>(sortiesRecentes);
            l.add(CodecAdmission.recensement(true, reglages.unite()));
            for (Lit lit : lits) if (lit.sejour != null) l.add(CodecAdmission.admission(lit.sejour));
            l.add(CodecAdmission.recensement(false, reglages.unite()));
            return l;
        } finally {
            verrou.unlock();
        }
    }

    /** Séjour en cours sur le lit de cet appareil. */
    public Optional<Sejour> sejourDe(String appareilId) {
        verrou.lock();
        try {
            for (Lit lit : lits) if (lit.appareil.appareilId().equals(appareilId)) return lit.sejour();
            return Optional.empty();
        } finally {
            verrou.unlock();
        }
    }

    /** Fin prévue du séjour du lit (sortie ou issue), ou prochaine admission si le lit est vide. */
    public Optional<Instant> prochainEvenement(String appareilId) {
        verrou.lock();
        try {
            for (Lit lit : lits) if (lit.appareil.appareilId().equals(appareilId)) return Optional.ofNullable(lit.prochain);
            return Optional.empty();
        } finally {
            verrou.unlock();
        }
    }

    public int litsOccupes() {
        verrou.lock();
        try {
            return (int) lits.stream().filter(l -> l.sejour != null).count();
        } finally {
            verrou.unlock();
        }
    }

    /** Pour les tests : issue tirée pour le séjour en cours du lit. */
    Optional<MotifSortie> issue(String appareilId) {
        verrou.lock();
        try {
            for (Lit lit : lits) {
                if (lit.appareil.appareilId().equals(appareilId) && lit.admission != null) return Optional.of(lit.admission.issue());
            }
            return Optional.empty();
        } finally {
            verrou.unlock();
        }
    }

    private Duration menage() {
        long min = reglages.menageMin().toMillis(), max = reglages.menageMax().toMillis();
        return Duration.ofMillis(min + (long) (aleatoire.nextDouble() * (max - min)));
    }

    private Duration echelle(Duration d) {
        return Duration.ofMillis(Math.max(1000, (long) (d.toMillis() / reglages.acceleration())));
    }

    @Override
    public void close() {
        if (tache != null) tache.shutdownNow();
    }
}
