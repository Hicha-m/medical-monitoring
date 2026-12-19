package com.medmon.persistance;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Conservation des mesures (ADR 0014, ADR 0016) : plus une mesure vieillit, moins elle est détaillée, et le tout
 * tient dans un budget de place réglable.
 * <ol>
 *   <li><b>Résumer</b> : les minutes terminées sont résumées dans {@code mesure_minute} (min, max, moyenne, nombre),
 *       puis les heures terminées dans {@code mesure_heure}. Rien n'est jamais supprimé avant d'avoir été résumé.</li>
 *   <li><b>Budget des mesures brutes</b> ({@code limiteBrutes}, 1 Go par défaut) : au-delà, les plus anciennes
 *       mesures brutes sont supprimées (leur résumé par minute reste). Elles le sont aussi au-delà de {@code brutes}
 *       (âge maximal).</li>
 *   <li><b>Long terme</b> (ADR 0018) : les mesures autour de chaque alerte sont copiées à part ; le détail d'un
 *       patient parti depuis plus de {@code apresSortie} (48 h) est supprimé ; les bilans de séjour sont faits par
 *       {@link BilansSejours}. Tout cela est gardé à vie.</li>
 *   <li><b>Budget total</b> ({@code limiteTotale}, 2 Go par défaut, brutes comprises) : au-delà, les résumés par
 *       minute les plus anciens sont supprimés (leur résumé par heure reste) ; si cela ne suffit pas, les résumés
 *       par heure les plus anciens sont supprimés à leur tour : c'est la seule perte définitive.</li>
 * </ol>
 * Un budget dépassé est ramené à 90 % de sa limite ({@link #CIBLE}) : sans cette marge, chaque tour supprimerait
 * quelques lignes. La place est estimée par « nombre de lignes × octets par ligne » mesurés (D-23) : la taille du
 * fichier, elle, ne diminue pas après une suppression (la place libérée est réutilisée par les nouvelles lignes),
 * elle ne peut donc pas piloter la purge.
 * Les alertes, acquittements, séjours et le journal d'audit ne sont jamais purgés ici.
 * Un seul tour à la fois (verrou) ; appelé périodiquement par le poste de surveillance.
 */
public final class Conservation {
    /** Une minute n'est résumée que lorsqu'elle ne peut plus recevoir de mesure (retard toléré : 30 s par défaut). */
    static final Duration MARGE = Duration.ofMinutes(2);
    /** Taille d'une plage d'agrégation : une requête courte plutôt qu'une énorme au premier démarrage. */
    static final Duration PAS = Duration.ofMinutes(10);
    static final Duration PAS_HEURES = Duration.ofHours(6);
    /** Mesures gardées autour du début de chaque alerte (ADR 0018). */
    public static final Duration AUTOUR_ALERTE = Duration.ofMinutes(5);
    /** Le détail des patients partis est cherché une fois par heure (parcourt les blocs anciens). */
    static final Duration INTERVALLE_PARTIS = Duration.ofHours(1);
    /** Un budget dépassé est ramené à cette fraction de sa limite. */
    static final double CIBLE = 0.9;

    /**
     * @param brutes       âge maximal des mesures brutes (au moins {@link #MARGE}) ; {@link Duration#ZERO} = sans
     *                     limite d'âge (ADR 0018 : le détail suit le séjour, voir {@code apresSortie})
     * @param agregats     âge maximal des résumés par minute ; {@link Duration#ZERO} = limité seulement par la taille
     * @param lot          nombre maximal de lignes supprimées par requête
     * @param limiteBrutes place maximale des mesures brutes, en octets (0 = pas de limite de taille)
     * @param limiteTotale place maximale de toutes les mesures (brutes et résumés), en octets (0 = pas de limite)
     * @param apresSortie  détail gardé après la sortie du patient ; {@link Duration#ZERO} = pas de suppression
     *                     liée au séjour
     */
    public record Regles(Duration brutes, Duration agregats, int lot, long limiteBrutes, long limiteTotale,
                         Duration apresSortie) {
        public Regles {
            Objects.requireNonNull(apresSortie, "apresSortie");
            if (apresSortie.isNegative()) throw new IllegalArgumentException("apresSortie doit être ≥ 0");
            Objects.requireNonNull(brutes, "brutes");
            Objects.requireNonNull(agregats, "agregats");
            if (brutes.isNegative() || (!brutes.isZero() && brutes.compareTo(MARGE) < 0)) {
                throw new IllegalArgumentException("brutes doit être 0 (sans limite d'âge) ou ≥ " + MARGE);
            }
            if (agregats.isNegative()) throw new IllegalArgumentException("agregats doit être ≥ 0");
            if (!agregats.isZero() && !brutes.isZero() && agregats.compareTo(brutes) < 0) {
                throw new IllegalArgumentException("agregats doit être ≥ brutes (ou 0 pour sans limite)");
            }
            if (lot < 1) throw new IllegalArgumentException("lot doit être ≥ 1");
            if (limiteBrutes < 0 || limiteTotale < 0) throw new IllegalArgumentException("limite de taille négative");
            if (limiteBrutes > 0 && limiteTotale > 0 && limiteTotale < limiteBrutes) {
                throw new IllegalArgumentException("la limite totale (" + Octets.lisible(limiteTotale)
                        + ") doit être ≥ la limite des mesures brutes (" + Octets.lisible(limiteBrutes) + ")");
            }
        }

        /** Détail gardé sans limite après la sortie (seuls l'âge et les budgets comptent). */
        public Regles(Duration brutes, Duration agregats, int lot, long limiteBrutes, long limiteTotale) {
            this(brutes, agregats, lot, limiteBrutes, limiteTotale, Duration.ZERO);
        }

        /** Sans limite de taille (comportement de l'ADR 0014). */
        public Regles(Duration brutes, Duration agregats, int lot) {
            this(brutes, agregats, lot, 0, 0);
        }
    }

    /** Résultat d'un tour. */
    public record Bilan(int agregatsCrees, long mesuresSupprimees, long agregatsSupprimes, Duration duree,
                        int agregatsHeureCrees, long agregatsHeureSupprimes) {
        public Bilan(int agregatsCrees, long mesuresSupprimees, long agregatsSupprimes, Duration duree) {
            this(agregatsCrees, mesuresSupprimees, agregatsSupprimes, duree, 0, 0);
        }
    }

    /** Place estimée de chaque niveau (octets), et taille réelle des tables sur le disque (-1 si inconnue). */
    public record Volumes(long brutes, long minutes, long heures, long disque) {
        public long total() { return brutes + minutes + heures; }
    }

    private final MesureRepository mesures;
    private final Regles regles;
    private final Clock horloge;
    private final ReentrantLock verrou = new ReentrantLock();
    /** Prochaine minute à résumer (null tant qu'on ne l'a pas lue en base). */
    private Instant curseur;
    /** Prochaine heure à résumer (null tant qu'on ne l'a pas lue en base). */
    private Instant curseurHeure;
    /**
     * Plus ancienne période connue de chaque niveau : lue en base une seule fois (sans index B-tree sur le temps,
     * MIN() parcourt toute la table), puis avancée à chaque purge. Peut être un peu trop ancienne, jamais trop récente.
     */
    private final java.util.EnumMap<NiveauDetail, Instant> plusAncien = new java.util.EnumMap<>(NiveauDetail.class);

    private final AtomicLong totalAgregats = new AtomicLong();
    private final AtomicLong totalAgregatsHeure = new AtomicLong();
    private final AtomicLong totalMesuresSupprimees = new AtomicLong();
    private final AtomicLong totalAgregatsSupprimes = new AtomicLong();
    private final AtomicLong totalAgregatsHeureSupprimes = new AtomicLong();
    private final AtomicLong echecs = new AtomicLong();
    private final AtomicLong totalContextes = new AtomicLong();
    private final AtomicLong totalPartisSupprimes = new AtomicLong();
    private Instant dernierePurgePartis;
    private volatile Bilan dernierBilan;
    private volatile Volumes derniersVolumes;

    public Conservation(MesureRepository mesures, Regles regles, Clock horloge) {
        this.mesures = Objects.requireNonNull(mesures, "mesures");
        this.regles = Objects.requireNonNull(regles, "regles");
        this.horloge = Objects.requireNonNull(horloge, "horloge");
    }

    /** Un tour complet. Une exception laisse les curseurs là où ils en étaient : le tour suivant reprend. */
    public Bilan executerUnTour() {
        verrou.lock();
        try {
            long debut = System.nanoTime();
            Instant maintenant = horloge.instant();

            // 1) Résumer : minutes terminées, puis heures entièrement résumées par minute.
            Instant fin = minute(maintenant.minus(MARGE));
            if (curseur == null) curseur = curseurInitial(fin);
            int crees = 0;
            while (curseur.isBefore(fin)) {
                Instant borne = min(curseur.plus(PAS), fin);
                crees += mesures.agreger(curseur, borne);
                curseur = borne;
            }
            Instant finHeure = heure(curseur);
            if (curseurHeure == null) curseurHeure = curseurHeureInitial(finHeure);
            int heuresCrees = 0;
            while (curseurHeure.isBefore(finHeure)) {
                Instant borne = min(curseurHeure.plus(PAS_HEURES), finHeure);
                heuresCrees += mesures.agregerHeures(curseurHeure, borne);
                curseurHeure = borne;
            }

            // 1 bis) Contexte des alertes : les blocs autour de chaque alerte sont copiés à part (gardés à vie), dès que
            // les 5 minutes qui suivent son début sont rangées en blocs.
            Instant alertesAvant = curseur.minus(AUTOUR_ALERTE).minus(Duration.ofMinutes(1));
            int n;
            do {
                n = mesures.capturerContextes(alertesAvant, AUTOUR_ALERTE);
                totalContextes.addAndGet(n);
            } while (n >= 50);

            // 2) Mesures brutes : âge maximal, puis budget. Jamais au-delà de ce qui est déjà résumé.
            long supprimees = regles.brutes().isZero() ? 0
                    : purger(NiveauDetail.BRUTES, min(maintenant.minus(regles.brutes()), curseur));
            supprimees += reduire(NiveauDetail.BRUTES, regles.limiteBrutes(), curseur, maintenant);

            // 2 bis) Détail des patients partis depuis plus de apresSortie (ou jamais admis) : supprimé, une fois par heure.
            if (!regles.apresSortie().isZero()
                    && (dernierePurgePartis == null || !maintenant.isBefore(dernierePurgePartis.plus(INTERVALLE_PARTIS)))) {
                Instant limite = min(maintenant.minus(regles.apresSortie()), curseur);
                long partis = 0;
                int p;
                do {
                    p = mesures.purgerPartis(Instant.EPOCH, limite, maintenant.minus(regles.apresSortie()), regles.lot());
                    partis += p;
                } while (p >= regles.lot());
                totalPartisSupprimes.addAndGet(partis);
                supprimees += partis;
                dernierePurgePartis = maintenant;
            }

            // 3) Résumés par minute : âge maximal (s'il y en a un), jamais au-delà de ce qui est résumé par heure.
            long agregatsSupprimes = regles.agregats().isZero() ? 0
                    : purger(NiveauDetail.MINUTE, min(maintenant.minus(regles.agregats()), curseurHeure));

            // 4) Budget total : les minutes les plus anciennes d'abord (leur heure reste), puis les heures.
            long heuresSupprimees = 0;
            if (regles.limiteTotale() > 0) {
                long autres = octets(NiveauDetail.BRUTES) + octets(NiveauDetail.HEURE);
                agregatsSupprimes += reduire(NiveauDetail.MINUTE, regles.limiteTotale() - autres, curseurHeure, maintenant);
                autres = octets(NiveauDetail.BRUTES) + octets(NiveauDetail.MINUTE);
                heuresSupprimees = reduire(NiveauDetail.HEURE, regles.limiteTotale() - autres, maintenant, maintenant);
                // Les mesures brutes seules dépassent le budget total (limiteBrutes = 0) : elles sont réduites aussi.
                autres = octets(NiveauDetail.MINUTE) + octets(NiveauDetail.HEURE);
                supprimees += reduire(NiveauDetail.BRUTES, Math.max(1, regles.limiteTotale() - autres), curseur, maintenant);
            }

            totalAgregats.addAndGet(crees);
            totalAgregatsHeure.addAndGet(heuresCrees);
            totalMesuresSupprimees.addAndGet(supprimees);
            totalAgregatsSupprimes.addAndGet(agregatsSupprimes);
            totalAgregatsHeureSupprimes.addAndGet(heuresSupprimees);
            derniersVolumes = new Volumes(octets(NiveauDetail.BRUTES), octets(NiveauDetail.MINUTE),
                    octets(NiveauDetail.HEURE), mesures.octetsSurDisque());
            Bilan bilan = new Bilan(crees, supprimees, agregatsSupprimes, Duration.ofNanos(System.nanoTime() - debut),
                    heuresCrees, heuresSupprimees);
            dernierBilan = bilan;
            return bilan;
        } catch (RuntimeException e) {
            echecs.incrementAndGet();
            throw e;
        } finally {
            verrou.unlock();
        }
    }

    private Instant curseurInitial(Instant fin) {
        Instant dernier = mesures.dernierAgregat();
        if (dernier != null) return dernier.plus(1, ChronoUnit.MINUTES);
        Instant premiere = mesures.premiereMesure();
        return premiere == null ? fin : min(minute(premiere), fin);
    }

    private Instant curseurHeureInitial(Instant finHeure) {
        Instant derniere = mesures.dernierAgregatHeure();
        if (derniere != null) return derniere.plus(1, ChronoUnit.HOURS);
        Instant premiere = mesures.plusAncien(NiveauDetail.MINUTE);
        return premiere == null ? finHeure : min(heure(premiere), finHeure);
    }

    private long octets(NiveauDetail niveau) {
        return mesures.lignes(niveau) * mesures.octetsParLigne(niveau);
    }

    /**
     * Si le niveau dépasse {@code limite} octets, supprime ses lignes les plus anciennes pour revenir à
     * {@link #CIBLE} × limite, sans dépasser {@code plafond} (ce qui n'est pas encore résumé au niveau suivant).
     * La date de coupure est estimée en supposant les lignes réparties régulièrement dans le temps ; une estimation
     * imparfaite est corrigée au tour suivant.
     */
    private long reduire(NiveauDetail niveau, long limite, Instant plafond, Instant maintenant) {
        if (limite == 0 && niveau == NiveauDetail.BRUTES) return 0;   // limiteBrutes = 0 : pas de budget
        long parLigne = mesures.octetsParLigne(niveau);
        long lignes = mesures.lignes(niveau);
        if (parLigne <= 0 || lignes == 0 || lignes * parLigne <= Math.max(limite, 0)) return 0;
        long cible = (long) (Math.max(limite, 0) * CIBLE) / parLigne;
        Instant premier = plusAncien.computeIfAbsent(niveau, mesures::plusAncien);
        if (premier == null) return 0;
        Instant dernier = min(plafond, maintenant);
        if (!premier.isBefore(dernier)) return 0;
        double fraction = Math.min(1, (double) (lignes - cible) / lignes);
        long etendue = Duration.between(premier, dernier).toMillis();
        Instant coupure = premier.plusMillis((long) Math.ceil(etendue * fraction));
        // Toujours avancer d'au moins une période, sinon une seule minute très chargée bloquerait la purge.
        Instant auMoins = premier.plus(1, niveau == NiveauDetail.HEURE ? ChronoUnit.HOURS : ChronoUnit.MINUTES);
        if (coupure.isBefore(auMoins)) coupure = auMoins;
        return purger(niveau, min(coupure, plafond));
    }

    private long purger(NiveauDetail niveau, Instant avant) {
        Instant connu = plusAncien.get(niveau);
        if (connu != null && !connu.isBefore(avant)) return 0;   // rien d'aussi ancien
        long total = 0;
        int n;
        do {
            n = switch (niveau) {
                case BRUTES -> mesures.purgerMesures(avant, regles.lot());
                case MINUTE -> mesures.purgerAgregats(avant, regles.lot());
                case HEURE -> mesures.purgerAgregatsHeure(avant, regles.lot());
            };
            total += n;
        } while (n >= regles.lot());
        if (connu != null) plusAncien.put(niveau, avant);   // tout ce qui précède « avant » est parti
        return total;
    }

    static Instant minute(Instant t) { return t.truncatedTo(ChronoUnit.MINUTES); }

    static Instant heure(Instant t) { return t.truncatedTo(ChronoUnit.HOURS); }

    private static Instant min(Instant a, Instant b) { return a.isBefore(b) ? a : b; }

    public Regles regles() { return regles; }
    public long totalAgregats() { return totalAgregats.get(); }
    public long totalAgregatsHeure() { return totalAgregatsHeure.get(); }
    public long totalMesuresSupprimees() { return totalMesuresSupprimees.get(); }
    public long totalAgregatsSupprimes() { return totalAgregatsSupprimes.get(); }
    public long totalAgregatsHeureSupprimes() { return totalAgregatsHeureSupprimes.get(); }
    public long echecs() { return echecs.get(); }
    /** Alertes dont les mesures autour ont été gardées. */
    public long totalContextes() { return totalContextes.get(); }
    /** Blocs de mesures supprimés parce que le patient est parti depuis plus de apresSortie. */
    public long totalPartisSupprimes() { return totalPartisSupprimes.get(); }
    /** Bilan du dernier tour réussi, ou null. */
    public Bilan dernierBilan() { return dernierBilan; }
    /** Place estimée au dernier tour réussi, ou null. */
    public Volumes derniersVolumes() { return derniersVolumes; }
}
