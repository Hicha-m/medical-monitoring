package com.medmon.simulateur;

import com.medmon.modele.TypeParametre;

import java.util.Random;

/**
 * Fréquence cardiaque réaliste d'un patient simulé.
 * <ul>
 *   <li>FC de base tirée entre 68 et 85 bpm ;</li>
 *   <li>en temps normal : marche aléatoire douce (±2 bpm par mesure) avec rappel vers la base ;</li>
 *   <li>avec la probabilité {@code probabiliteAnomalie} à chaque mesure normale, un épisode
 *       anormal de 10 à 20 mesures démarre : tachycardie (montée progressive vers 120-140) ou
 *       bradycardie (descente vers 40-50) pendant la première moitié, puis retour progressif
 *       vers la base pendant la seconde moitié.</li>
 * </ul>
 * Les valeurs restent toujours dans [{@value #MIN}, {@value #MAX}].
 * Le {@link Random} est injecté : une graine fixe rend la suite reproductible (tests).
 */
public final class GenerateurFrequenceCardiaque implements GenerateurParametre {
    static final double MIN = 30;
    static final double MAX = 200;

    /** Part de l'écart à la base rattrapée à chaque mesure normale. */
    private static final double RAPPEL_NORMAL = 0.1;
    /** Part de l'écart à la cible rattrapée à chaque mesure pendant un épisode. */
    private static final double RAPPEL_EPISODE = 0.3;

    private final Random aleatoire;
    private volatile double probabiliteAnomalie;
    private volatile double base;
    private double valeur;

    private EtatPatient etat = EtatPatient.NORMAL;
    private double cibleEpisode;
    private int dureeEpisode;
    private int mesuresDansEpisode;

    /** FC de base imposée (pathologie du patient, voir {@link HopitalSimule}). */
    public GenerateurFrequenceCardiaque(Random aleatoire, double probabiliteAnomalie, double base) {
        this(aleatoire, probabiliteAnomalie);
        this.base = base;
        this.valeur = base;
    }

    /** Change la FC de base (le patient s'améliore avec le traitement) ; la valeur y revient doucement. */
    public void definirBase(double nouvelle) { this.base = nouvelle; }

    public GenerateurFrequenceCardiaque(Random aleatoire, double probabiliteAnomalie) {
        if (probabiliteAnomalie < 0 || probabiliteAnomalie > 1) {
            throw new IllegalArgumentException("probabiliteAnomalie hors de [0, 1] : " + probabiliteAnomalie);
        }
        this.aleatoire = aleatoire;
        this.probabiliteAnomalie = probabiliteAnomalie;
        this.base = entre(68, 85);
        this.valeur = base;
    }

    @Override
    public TypeParametre type() { return TypeParametre.FREQUENCE_CARDIAQUE; }

    @Override
    public void definirProbabiliteAnomalie(double p) {
        if (p < 0 || p > 1) throw new IllegalArgumentException("probabilité hors de [0, 1] : " + p);
        probabiliteAnomalie = p;
    }

    @Override
    public EtatPatient etat() { return etat; }

    /** FC de base de ce patient. */
    public double base() { return base; }

    @Override
    public double suivante() {
        if (etat == EtatPatient.NORMAL && aleatoire.nextDouble() < probabiliteAnomalie) {
            declencherEpisode(aleatoire.nextBoolean() ? EtatPatient.EPISODE_HAUT : EtatPatient.EPISODE_BAS);
        }
        if (etat == EtatPatient.NORMAL) {
            valeur += entre(-2, 2) + RAPPEL_NORMAL * (base - valeur);
        } else {
            mesuresDansEpisode++;
            boolean phaseAller = mesuresDansEpisode <= dureeEpisode / 2;
            double cible = phaseAller ? cibleEpisode : base;
            valeur += RAPPEL_EPISODE * (cible - valeur) + entre(-1, 1);
            if (mesuresDansEpisode >= dureeEpisode) {
                etat = EtatPatient.NORMAL;
            }
        }
        valeur = Math.max(MIN, Math.min(MAX, valeur));
        return valeur;
    }

    /**
     * Démarre immédiatement un épisode anormal (utilisé par le tirage aléatoire, et par les tests
     * pour forcer un scénario). Sans effet si {@code type} vaut NORMAL.
     */
    public void declencherEpisode(EtatPatient type) {
        if (type == EtatPatient.NORMAL) return;
        etat = type;
        cibleEpisode = type == EtatPatient.EPISODE_HAUT ? entre(120, 140) : entre(40, 50);
        dureeEpisode = 10 + aleatoire.nextInt(11);
        mesuresDansEpisode = 0;
    }

    private double entre(double min, double max) {
        return min + aleatoire.nextDouble() * (max - min);
    }
}
