package com.medmon.modele;

/**
 * Paramètres vitaux surveillés (ceux de la consigne : fréquence cardiaque, tension, SpO2, plus la fréquence
 * respiratoire et la température, qui complètent les constantes relevées par une infirmière et le score NEWS2).
 * Ajouter un paramètre = ajouter une constante ici + ses seuils dans la configuration ; le reste est générique.
 * <p>La plage « plausible » est ce qu'un capteur en état de marche peut renvoyer : au-delà, la mesure est refusée
 * à la réception (artefact ou injection), elle ne déclenche pas d'alerte.</p>
 * La tension artérielle est mesurée en deux valeurs (systolique et diastolique) envoyées ensemble par le brassard :
 * deux paramètres, pour que chacune ait ses seuils et ses alertes.
 */
public enum TypeParametre {
    /** 0 (arrêt) à 350 bpm. */
    FREQUENCE_CARDIAQUE("Fréquence cardiaque", "bpm", 0, 350),
    /**
     * Saturation pulsée en oxygène : 1 à 100 %. Très basse, la valeur est imprécise, mais la refuser cacherait une
     * détresse et laisserait croire à un capteur débranché. 0 reste refusé : l'oxymètre ne trouve pas de pouls.
     */
    SATURATION_OXYGENE("Saturation en oxygène", "%", 1, 100),
    /** Pression artérielle systolique : 30 à 300 mmHg. */
    PRESSION_SYSTOLIQUE("Pression artérielle systolique", "mmHg", 30, 300),
    /** Pression artérielle diastolique : 10 à 200 mmHg. */
    PRESSION_DIASTOLIQUE("Pression artérielle diastolique", "mmHg", 10, 200),
    /** 0 (apnée) à 80 cycles par minute. */
    FREQUENCE_RESPIRATOIRE("Fréquence respiratoire", "/min", 0, 80),
    /** Température corporelle : 25 à 45 °C. */
    TEMPERATURE("Température", "°C", 25, 45);

    private final String libelle;
    private final String unite;
    private final double plausibleMin;
    private final double plausibleMax;

    TypeParametre(String libelle, String unite, double plausibleMin, double plausibleMax) {
        this.libelle = libelle;
        this.unite = unite;
        this.plausibleMin = plausibleMin;
        this.plausibleMax = plausibleMax;
    }

    /** Valeur la plus basse qu'un capteur en état de marche peut renvoyer ; en dessous, la mesure est refusée. */
    public double plausibleMin() { return plausibleMin; }
    /** Valeur la plus haute qu'un capteur en état de marche peut renvoyer ; au-dessus, la mesure est refusée. */
    public double plausibleMax() { return plausibleMax; }

    public String libelle() { return libelle; }
    public String unite() { return unite; }

    /**
     * Code stocké en base (colonne {@code type} SMALLINT des tables de mesures) : 2 octets au lieu du nom en texte
     * (jusqu'à 23 octets). Stable : ne jamais réordonner les constantes, en ajouter à la fin.
     */
    public short code() { return (short) (ordinal() + 1); }

    private static final TypeParametre[] PAR_CODE = values();

    /** Type correspondant à un code lu en base. */
    public static TypeParametre depuisCode(int code) {
        if (code < 1 || code > PAR_CODE.length) throw new IllegalArgumentException("code de paramètre inconnu : " + code);
        return PAR_CODE[code - 1];
    }
}
