package com.medmon.persistance;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Durée de conservation des mesures (ADR 0014). À 1000 patients, les mesures brutes pèsent environ 39 Go par
 * jour : sans limite, un disque de 100 Go est plein en moins de trois jours. À chaque tour :
 * <ol>
 *   <li>les minutes terminées sont résumées dans {@code mesure_minute} (min, max, moyenne, nombre) ;</li>
 *   <li>les mesures brutes plus anciennes que {@code brutes} sont supprimées par lots, jamais avant d'avoir été
 *       résumées ;</li>
 *   <li>les résumés plus anciens que {@code agregats} sont supprimés (sauf si {@code agregats} vaut zéro).</li>
 * </ol>
 * Les alertes, acquittements et le journal d'audit ne sont jamais purgés ici.
 * Un seul tour à la fois (verrou) ; appelé périodiquement par le poste de surveillance.
 */
public final class Conservation {
    /** Une minute n'est résumée que lorsqu'elle ne peut plus recevoir de mesure (retard toléré : 30 s par défaut). */
    static final Duration MARGE = Duration.ofMinutes(2);
    /** Taille d'une plage d'agrégation : une requête courte plutôt qu'une énorme au premier démarrage. */
    static final Duration PAS = Duration.ofMinutes(10);

    /**
     * @param brutes   durée de conservation des mesures brutes (au moins {@link #MARGE})
     * @param agregats durée de conservation des agrégats par minute ; {@link Duration#ZERO} = sans limite
     * @param lot      nombre maximal de lignes supprimées par requête
     */
    public record Regles(Duration brutes, Duration agregats, int lot) {
        public Regles {
            Objects.requireNonNull(brutes, "brutes");
            Objects.requireNonNull(agregats, "agregats");
            if (brutes.compareTo(MARGE) < 0) throw new IllegalArgumentException("brutes doit être ≥ " + MARGE);
            if (agregats.isNegative()) throw new IllegalArgumentException("agregats doit être ≥ 0");
            if (!agregats.isZero() && agregats.compareTo(brutes) < 0) {
                throw new IllegalArgumentException("agregats doit être ≥ brutes (ou 0 pour sans limite)");
            }
            if (lot < 1) throw new IllegalArgumentException("lot doit être ≥ 1");
        }
    }

    /** Résultat d'un tour. */
    public record Bilan(int agregatsCrees, long mesuresSupprimees, long agregatsSupprimes, Duration duree) { }

    private final MesureRepository mesures;
    private final Regles regles;
    private final Clock horloge;
    private final ReentrantLock verrou = new ReentrantLock();
    /** Prochaine minute à résumer (null tant qu'on ne l'a pas lue en base). */
    private Instant curseur;

    private final AtomicLong totalAgregats = new AtomicLong();
    private final AtomicLong totalMesuresSupprimees = new AtomicLong();
    private final AtomicLong totalAgregatsSupprimes = new AtomicLong();
    private final AtomicLong echecs = new AtomicLong();
    private volatile Bilan dernierBilan;

    public Conservation(MesureRepository mesures, Regles regles, Clock horloge) {
        this.mesures = Objects.requireNonNull(mesures, "mesures");
        this.regles = Objects.requireNonNull(regles, "regles");
        this.horloge = Objects.requireNonNull(horloge, "horloge");
    }

    /** Un tour complet. Une exception laisse le curseur là où il en était : le tour suivant reprend. */
    public Bilan executerUnTour() {
        verrou.lock();
        try {
            long debut = System.nanoTime();
            Instant maintenant = horloge.instant();
            Instant fin = minute(maintenant.minus(MARGE));
            if (curseur == null) curseur = curseurInitial(fin);

            int crees = 0;
            while (curseur.isBefore(fin)) {
                Instant borne = min(curseur.plus(PAS), fin);
                crees += mesures.agreger(curseur, borne);
                curseur = borne;
            }

            // Jamais au-delà de ce qui est déjà résumé : une panne d'agrégation ne fait pas perdre de données.
            Instant limiteBrutes = min(maintenant.minus(regles.brutes()), curseur);
            long supprimees = purger(true, limiteBrutes);
            long agregatsSupprimes = regles.agregats().isZero() ? 0 : purger(false, maintenant.minus(regles.agregats()));

            totalAgregats.addAndGet(crees);
            totalMesuresSupprimees.addAndGet(supprimees);
            totalAgregatsSupprimes.addAndGet(agregatsSupprimes);
            Bilan bilan = new Bilan(crees, supprimees, agregatsSupprimes, Duration.ofNanos(System.nanoTime() - debut));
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

    private long purger(boolean brutes, Instant avant) {
        long total = 0;
        int n;
        do {
            n = brutes ? mesures.purgerMesures(avant, regles.lot()) : mesures.purgerAgregats(avant, regles.lot());
            total += n;
        } while (n >= regles.lot());
        return total;
    }

    static Instant minute(Instant t) { return t.truncatedTo(ChronoUnit.MINUTES); }

    private static Instant min(Instant a, Instant b) { return a.isBefore(b) ? a : b; }

    public Regles regles() { return regles; }
    public long totalAgregats() { return totalAgregats.get(); }
    public long totalMesuresSupprimees() { return totalMesuresSupprimees.get(); }
    public long totalAgregatsSupprimes() { return totalAgregatsSupprimes.get(); }
    public long echecs() { return echecs.get(); }
    /** Bilan du dernier tour réussi, ou null. */
    public Bilan dernierBilan() { return dernierBilan; }
}
