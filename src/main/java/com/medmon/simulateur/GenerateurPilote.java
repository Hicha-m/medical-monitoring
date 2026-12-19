package com.medmon.simulateur;

import com.medmon.modele.TypeParametre;

import java.util.Random;
import java.util.function.LongSupplier;

/**
 * Enveloppe d'un générateur que le panneau de régie peut prendre en main.
 * <ul>
 *   <li><b>automatique</b> (par défaut) : la valeur est celle du générateur enveloppé (marche aléatoire, épisodes) ;</li>
 *   <li><b>consigne</b> : la valeur va de la valeur actuelle à la cible en suivant une rampe douce de la durée
 *       demandée, puis y reste (avec un léger bruit de capteur, sauf à 0 : asystolie, apnée) ;</li>
 *   <li><b>relâché</b> : rampe inverse de la valeur actuelle vers la valeur du générateur, puis retour à l'automatique.</li>
 * </ul>
 * Le générateur enveloppé avance à chaque mesure, même sous consigne : au relâchement, il reprend là où il en est.
 * <p>Fils d'exécution : {@link #suivante()} est appelée par le thread de l'appareil, les commandes par la régie.
 * La consigne est un objet immuable publié par une référence atomique ; l'épisode demandé est appliqué par le thread de
 * l'appareil, à la mesure suivante, pour ne jamais toucher l'état interne du générateur depuis un autre thread.</p>
 */
public final class GenerateurPilote implements GenerateurParametre {

    /** Consigne en cours. {@code relache} : la cible est la valeur automatique (retour progressif). */
    record Consigne(double depart, double cible, long debutMs, long transitionMs, boolean relache) {
        double avancement(long maintenantMs) {
            if (transitionMs <= 0) return 1;
            return Math.max(0, Math.min(1, (maintenantMs - debutMs) / (double) transitionMs));
        }
    }

    private final GenerateurParametre interne;
    private final LongSupplier horlogeMs;
    private final Random bruit;
    private final java.util.concurrent.atomic.AtomicReference<Consigne> consigne = new java.util.concurrent.atomic.AtomicReference<>();
    private volatile double derniere = Double.NaN;
    private volatile EtatPatient episodeDemande;

    public GenerateurPilote(GenerateurParametre interne, Random bruit) {
        this(interne, bruit, System::currentTimeMillis);
    }

    GenerateurPilote(GenerateurParametre interne, Random bruit, LongSupplier horlogeMs) {
        this.interne = interne;
        this.bruit = bruit;
        this.horlogeMs = horlogeMs;
    }

    @Override public TypeParametre type() { return interne.type(); }

    /** Générateur enveloppé. */
    public GenerateurParametre interne() { return interne; }

    @Override public EtatPatient etat() { return interne.etat(); }

    @Override
    public void definirProbabiliteAnomalie(double probabilite) { interne.definirProbabiliteAnomalie(probabilite); }

    /** Demande un épisode aléatoire au générateur (appliqué à la mesure suivante). */
    @Override
    public void declencherEpisode(EtatPatient type) { episodeDemande = type; }

    /** Dernière valeur produite (NaN avant la première mesure). */
    public double derniere() { return derniere; }

    /** Vrai si une consigne (ou un retour progressif) est en cours. */
    public boolean pilote() { return consigne.get() != null; }

    /** Cible de la consigne en cours, ou NaN (automatique ou retour en cours). */
    public double cible() {
        Consigne c = consigne.get();
        return c == null || c.relache() ? Double.NaN : c.cible();
    }

    /** Va vers {@code cible} en {@code transitionMs} (0 : saut immédiat), puis y reste jusqu'à nouvel ordre. */
    public void fixer(double cible, long transitionMs) {
        if (Double.isNaN(cible) || Double.isInfinite(cible)) throw new IllegalArgumentException("cible non finie");
        consigne.set(new Consigne(depart(), cible, horlogeMs.getAsLong(), Math.max(0, transitionMs), false));
    }

    /** Rend la main au générateur, en revenant vers sa valeur en {@code transitionMs}. */
    public void relacher(long transitionMs) {
        if (consigne.get() == null) return;
        consigne.set(new Consigne(depart(), Double.NaN, horlogeMs.getAsLong(), Math.max(0, transitionMs), true));
    }

    private double depart() {
        double d = derniere;
        return Double.isNaN(d) ? interneCourante() : d;
    }

    /** Avant toute mesure, la valeur de départ est la première valeur du générateur. */
    private double interneCourante() {
        return interne instanceof GenerateurVital v ? v.derniere() : Double.NaN;
    }

    @Override
    public double suivante() {
        EtatPatient e = episodeDemande;
        if (e != null) {
            episodeDemande = null;
            interne.declencherEpisode(e);
        }
        double auto = interne.suivante();
        Consigne c = consigne.get();
        double v;
        if (c == null) {
            v = auto;
        } else {
            double depart = Double.isNaN(c.depart()) ? auto : c.depart();
            double p = c.avancement(horlogeMs.getAsLong());
            double cible = c.relache() ? auto : c.cible();
            v = depart + (cible - depart) * lisse(p);
            if (!c.relache() && cible != 0) v += (bruit.nextDouble() * 2 - 1) * amplitudeBruit(type());
            // Retour terminé : automatique, sauf si une nouvelle consigne a été posée entre-temps (compareAndSet).
            if (c.relache() && p >= 1) consigne.compareAndSet(c, null);
            v = Math.max(0, v);
        }
        derniere = v;
        return v;
    }

    /** Courbe en S : départ et arrivée en douceur, comme une vraie évolution physiologique. */
    static double lisse(double p) {
        return p * p * (3 - 2 * p);
    }

    /** Bruit de capteur autour d'une consigne : la courbe reste vivante sans masquer la tendance. */
    static double amplitudeBruit(TypeParametre t) {
        return switch (t) {
            case FREQUENCE_CARDIAQUE -> 1.0;
            case SATURATION_OXYGENE -> 0.3;
            case PRESSION_SYSTOLIQUE -> 1.5;
            case PRESSION_DIASTOLIQUE -> 1.0;
            case FREQUENCE_RESPIRATOIRE -> 0.4;
            case TEMPERATURE -> 0.03;
        };
    }
}
