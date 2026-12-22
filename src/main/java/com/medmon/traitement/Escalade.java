package com.medmon.traitement;

import com.medmon.modele.Alerte;
import com.medmon.modele.Gravite;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Escalade des alertes que personne n'acquitte (ADR 0023) :
 * <ol>
 *   <li>niveau {@link #RAPPEL} : la sonnerie reprend, plus pressante, sur tous les écrans du service ;</li>
 *   <li>niveau {@link #MEDECIN} : le médecin est appelé (bandeau et sonnerie sur les écrans des médecins).</li>
 * </ol>
 * Une alerte critique monte plus vite qu'un avertissement. L'acquittement arrête tout ; une alerte qui se ferme seule
 * n'escalade plus. Une alerte acquittée qui s'aggrave devient une nouvelle alerte ({@link MoteurAlertes}) : elle repart
 * de zéro, l'acquittement de l'avertissement ne fait pas taire l'urgence.
 *
 * <p>Le délai court depuis l'instant où le serveur a vu l'alerte ouverte, pas depuis le début de l'épisode : un
 * avertissement confirmé après 10 s ne perd pas 10 s de délai. Pour une alerte reprise en base après un redémarrage,
 * il court depuis le début de l'épisode : un redémarrage ne remet pas le compteur à zéro.</p>
 *
 * <p>Calculée côté serveur, chaque seconde : elle a lieu même si aucun navigateur n'est ouvert, et tous les écrans
 * voient la même chose. Thread-safe.</p>
 */
public final class Escalade {
    /** Rappel à toute l'équipe présente. */
    public static final int RAPPEL = 1;
    /** Appel du médecin. */
    public static final int MEDECIN = 2;

    /** Délais sans acquittement, depuis l'ouverture. Zéro : ce niveau n'existe pas. */
    public record Delais(Duration rappel, Duration medecin) {
        public Delais {
            Objects.requireNonNull(rappel, "rappel");
            Objects.requireNonNull(medecin, "medecin");
            if (rappel.isNegative() || medecin.isNegative()) throw new IllegalArgumentException("délai négatif");
            if (!rappel.isZero() && !medecin.isZero() && medecin.compareTo(rappel) <= 0) {
                throw new IllegalArgumentException("l'appel du médecin doit venir après le rappel");
            }
        }

        int niveau(Duration attente) {
            if (!medecin.isZero() && attente.compareTo(medecin) >= 0) return MEDECIN;
            if (!rappel.isZero() && attente.compareTo(rappel) >= 0) return RAPPEL;
            return 0;
        }
    }

    /** Passage d'une alerte à un niveau d'escalade. */
    public record Evenement(Alerte alerte, int niveau, Instant a) {}

    /** Une alerte garde la même clé avant et après avoir reçu son id (base en panne). */
    private record Cle(String patientId, Object type, Object niveau, Gravite gravite, Instant debut) {
        static Cle de(Alerte a) { return new Cle(a.patientId(), a.type(), a.niveau(), a.gravite(), a.debut()); }
    }

    private static final class Suivi {
        final Instant depuis;
        Evenement dernier;
        Long id;

        Suivi(Instant depuis) { this.depuis = depuis; }
    }

    private final Delais critique;
    private final Delais avertissement;
    private final Supplier<? extends Collection<Alerte>> actives;
    private final Consumer<Evenement> publication;
    private final Map<Cle, Suivi> suivis = new HashMap<>();
    private final Set<Long> acquittees = new HashSet<>();

    /**
     * @param actives     alertes en cours (ex. {@code moteur::alertesActives})
     * @param publication reçoit chaque passage de niveau (diffusion, journal d'audit)
     */
    public Escalade(Delais critique, Delais avertissement, Supplier<? extends Collection<Alerte>> actives,
                    Consumer<Evenement> publication) {
        this.critique = Objects.requireNonNull(critique, "critique");
        this.avertissement = Objects.requireNonNull(avertissement, "avertissement");
        this.actives = Objects.requireNonNull(actives, "actives");
        this.publication = Objects.requireNonNull(publication, "publication");
    }

    /** Au démarrage : alertes reprises en base (le délai court depuis leur début) et acquittements déjà enregistrés. */
    public synchronized void reprendre(Collection<Alerte> reprises, Collection<Long> idsAcquittes) {
        for (Alerte a : reprises) suivis.putIfAbsent(Cle.de(a), new Suivi(a.debut()));
        acquittees.addAll(idsAcquittes);
    }

    /** Un soignant a pris l'alerte en compte : elle n'escalade plus. */
    public synchronized void acquitter(long alerteId) {
        acquittees.add(alerteId);
    }

    /**
     * Un tour de veille. Les passages de niveau sont publiés hors du verrou : une diffusion ou une base lente ne
     * retarde pas un acquittement.
     *
     * @return nombre de passages de niveau
     */
    public int verifier(Instant maintenant) {
        List<Evenement> passages = new ArrayList<>();
        // Lues hors du verrou : le moteur a les siens.
        List<Alerte> enCours = List.copyOf(actives.get());
        synchronized (this) {
            Set<Cle> cles = new HashSet<>();
            for (Alerte a : enCours) {
                Cle cle = Cle.de(a);
                cles.add(cle);
                Suivi s = suivis.computeIfAbsent(cle, k -> new Suivi(maintenant));
                if (a.id() != null) s.id = a.id();
                if (a.id() != null && acquittees.contains(a.id())) {
                    s.dernier = null;
                    continue;
                }
                Delais d = a.gravite() == Gravite.CRITIQUE ? critique : avertissement;
                int niveau = d.niveau(Duration.between(s.depuis, maintenant));
                if (niveau > (s.dernier == null ? 0 : s.dernier.niveau())) {
                    s.dernier = new Evenement(a, niveau, maintenant);
                    passages.add(s.dernier);
                } else if (s.dernier != null && s.dernier.alerte().id() == null && a.id() != null) {
                    s.dernier = new Evenement(a, s.dernier.niveau(), s.dernier.a());   // enregistrée entre-temps
                }
            }
            // Alertes terminées : oubliées avec leur acquittement. Un acquittement dont l'alerte n'a pas encore été vue
            // par ce tour (ouverte à l'instant) est gardé.
            suivis.entrySet().removeIf(e -> {
                if (cles.contains(e.getKey())) return false;
                if (e.getValue().id != null) acquittees.remove(e.getValue().id);
                return true;
            });
        }
        passages.forEach(publication);
        return passages.size();
    }

    /** Alertes escaladées et toujours sans réponse, les plus hautes d'abord (écran qui se connecte). */
    public synchronized List<Evenement> enCours() {
        return suivis.values().stream().map(s -> s.dernier)
                .filter(e -> e != null && (e.alerte().id() == null || !acquittees.contains(e.alerte().id())))
                .sorted(Comparator.comparingInt(Evenement::niveau).reversed().thenComparing(Evenement::a))
                .toList();
    }
}
