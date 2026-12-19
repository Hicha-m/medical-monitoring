package com.medmon.simulateur;

import com.medmon.modele.TypeParametre;

import java.util.Random;

/**
 * Générateur générique d'un paramètre vital, réglé par un {@link Profil} : même comportement que
 * {@link GenerateurFrequenceCardiaque} (valeur de base propre au patient, marche aléatoire avec rappel, épisodes
 * anormaux qui montent puis redescendent), avec les plages de chaque paramètre.
 * Les profils sont des valeurs de simulation plausibles pour un adulte hospitalisé, pas des références cliniques :
 * les seuils d'alerte, eux, sont dans la configuration et justifiés dans docs/decisions.md (D-18).
 */
public final class GenerateurVital implements GenerateurParametre {

    /**
     * @param baseMin,baseMax     plage de tirage de la valeur de base du patient
     * @param bruit               variation maximale d'une mesure à l'autre en temps normal
     * @param min,max             bornes de la valeur simulée
     * @param hautMin,hautMax     cible d'un épisode haut
     * @param basMin,basMax       cible d'un épisode bas
     * @param partHaut            part des épisodes qui sont hauts (0 : que des épisodes bas, ex. désaturation)
     * @param haut,bas            nom des épisodes pour le journal du simulateur
     */
    public record Profil(TypeParametre type, double baseMin, double baseMax, double bruit, double min, double max,
                         double hautMin, double hautMax, double basMin, double basMax, double partHaut,
                         String haut, String bas) {}

    public static final Profil SATURATION = new Profil(TypeParametre.SATURATION_OXYGENE, 96.5, 99, 0.4, 70, 100,
            100, 100, 84, 89, 0, "", "désaturation");
    public static final Profil SYSTOLIQUE = new Profil(TypeParametre.PRESSION_SYSTOLIQUE, 114, 128, 2, 60, 230,
            165, 195, 78, 88, 0.5, "poussée hypertensive", "hypotension");
    public static final Profil RESPIRATION = new Profil(TypeParametre.FREQUENCE_RESPIRATOIRE, 14.5, 18, 0.5, 4, 45,
            25, 32, 6, 9, 0.6, "tachypnée", "bradypnée");
    public static final Profil TEMPERATURE = new Profil(TypeParametre.TEMPERATURE, 36.4, 37.2, 0.05, 33, 42,
            38.6, 40.3, 34.6, 35.4, 0.8, "fièvre", "hypothermie");

    private static final double RAPPEL_NORMAL = 0.1;
    private static final double RAPPEL_EPISODE = 0.3;

    private final Profil profil;
    private final Random aleatoire;
    private volatile double probabiliteAnomalie;
    private volatile double base;
    private double valeur;
    private EtatPatient etat = EtatPatient.NORMAL;
    private double cibleEpisode;
    private int dureeEpisode;
    private int mesuresDansEpisode;

    public GenerateurVital(Profil profil, Random aleatoire, double probabiliteAnomalie) {
        if (probabiliteAnomalie < 0 || probabiliteAnomalie > 1) {
            throw new IllegalArgumentException("probabiliteAnomalie hors de [0, 1] : " + probabiliteAnomalie);
        }
        this.profil = profil;
        this.aleatoire = aleatoire;
        this.probabiliteAnomalie = probabiliteAnomalie;
        this.base = entre(profil.baseMin(), profil.baseMax());
        this.valeur = base;
    }

    /** Base imposée (pathologie du patient, voir {@link HopitalSimule}). */
    public GenerateurVital(Profil profil, Random aleatoire, double probabiliteAnomalie, double base) {
        this(profil, aleatoire, probabiliteAnomalie);
        this.base = base;
        this.valeur = base;
    }

    /** Change la valeur de base (le patient s'améliore avec le traitement) ; la valeur y revient doucement. */
    public void definirBase(double nouvelle) { this.base = nouvelle; }

    public double base() { return base; }

    public Profil profil() { return profil; }

    @Override public TypeParametre type() { return profil.type(); }

    @Override
    public void definirProbabiliteAnomalie(double p) {
        if (p < 0 || p > 1) throw new IllegalArgumentException("probabilité hors de [0, 1] : " + p);
        probabiliteAnomalie = p;
    }

    @Override public EtatPatient etat() { return etat; }

    /** Dernière valeur produite. */
    public double derniere() { return valeur; }

    public String libelleEpisode(EtatPatient e) {
        return e == EtatPatient.EPISODE_HAUT ? profil.haut() : e == EtatPatient.EPISODE_BAS ? profil.bas() : "normal";
    }

    @Override
    public double suivante() {
        if (etat == EtatPatient.NORMAL && aleatoire.nextDouble() < probabiliteAnomalie) {
            declencherEpisode(aleatoire.nextDouble() < profil.partHaut() ? EtatPatient.EPISODE_HAUT : EtatPatient.EPISODE_BAS);
        }
        if (etat == EtatPatient.NORMAL) {
            valeur += entre(-profil.bruit(), profil.bruit()) + RAPPEL_NORMAL * (base - valeur);
        } else {
            mesuresDansEpisode++;
            double cible = mesuresDansEpisode <= dureeEpisode / 2 ? cibleEpisode : base;
            valeur += RAPPEL_EPISODE * (cible - valeur) + entre(-profil.bruit() / 2, profil.bruit() / 2);
            if (mesuresDansEpisode >= dureeEpisode) etat = EtatPatient.NORMAL;
        }
        valeur = Math.max(profil.min(), Math.min(profil.max(), valeur));
        return valeur;
    }

    /** Démarre un épisode anormal tout de suite (tirage aléatoire, ou tests). Sans effet pour NORMAL. */
    public void declencherEpisode(EtatPatient type) {
        if (type == EtatPatient.NORMAL) return;
        etat = type;
        cibleEpisode = type == EtatPatient.EPISODE_HAUT ? entre(profil.hautMin(), profil.hautMax())
                : entre(profil.basMin(), profil.basMax());
        dureeEpisode = 10 + aleatoire.nextInt(11);
        mesuresDansEpisode = 0;
    }

    private double entre(double a, double b) {
        return a + aleatoire.nextDouble() * (b - a);
    }
}
