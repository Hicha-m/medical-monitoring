package com.medmon.patients;

import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Motifs d'hospitalisation des deux services surveillés ({@link UniteSoins}, ADR 0037) : une unité de surveillance
 * continue reçoit des patients de plusieurs spécialités, une réanimation ceux dont un organe est défaillant. Un patient
 * de l'USC transféré en réanimation garde sa pathologie. Chaque pathologie décide de trois choses :
 * <ul>
 *   <li><b>la physiologie simulée</b> : valeurs de base des constantes à l'admission (un patient BPCO vit à 90 % de
 *       SpO2, un patient septique a de la fièvre et une fréquence cardiaque élevée), qui reviennent vers la normale
 *       au fil du traitement ;</li>
 *   <li><b>les seuils d'alerte</b> : plage normale et seuils critiques adaptés. Avec les seuils d'un adulte sain,
 *       le patient BPCO sonnerait en permanence (fatigue d'alarme), et le patient qui saigne ne sonnerait pas assez
 *       tôt. Les écarts aux seuils par défaut sont justifiés dans docs/patients.md et sont à valider par un
 *       soignant ;</li>
 *   <li><b>le séjour</b> : durée habituelle, âge et sexe des patients, risques (aggravation, décès).</li>
 * </ul>
 * Notation compacte des deux tables : {@code "FC 85 100"} = base tirée entre 85 et 100 ;
 * {@code "SPO2 88 100 85 -"} = plage normale 88–100, critique sous 85, pas de critique haut ;
 * {@code _} = garder la valeur par défaut de la configuration. Abréviations : FC, SPO2, PAS, PAD, FR, T.
 */
public enum Pathologie {
    INSUFFISANCE_CARDIAQUE("Insuffisance cardiaque décompensée", "Cardiologie", 5, 10, 60, 92, 0.45, 10,
            "Insuffisance cardiaque chronique;Hypertension artérielle;Fibrillation atriale;Diabète de type 2",
            "Furosémide, bisoprolol, ramipril",
            physio("FC 82 92", "SPO2 94 96", "FR 17 19", "PAS 112 122", "T 36.4 37.0"),
            seuils("SPO2 92 100 88 _", "FC _ 110 _ _", "FR _ 22 _ _"), 1.3, 0.015, 0.03),
    SYNDROME_CORONARIEN("Syndrome coronarien aigu, angioplastie", "Cardiologie", 3, 6, 45, 85, 0.3, 10,
            "Tabagisme;Dyslipidémie;Hypertension artérielle;Diabète de type 2",
            "Aspirine, ticagrélor, bisoprolol, atorvastatine",
            physio("FC 62 72", "SPO2 96.5 98.5", "PAS 112 124"),
            // Sous bêtabloquant, une FC de 55 est attendue ; une tension haute fatigue le cœur qui vient de souffrir.
            seuils("FC 50 100 40 130", "PAS 95 140 85 170"), 1.2, 0.01, 0.03),
    FIBRILLATION_ATRIALE("Fibrillation atriale rapide", "Cardiologie", 2, 5, 55, 90, 0.5, 6,
            "Hypertension artérielle;Insuffisance cardiaque;Hypothyroïdie",
            "Apixaban, bisoprolol",
            physio("FC 86 96", "PAS 112 126"),
            // Une FC à 100 est l'objectif du traitement, pas une alerte ; 120 reste à surveiller.
            seuils("FC 55 120 40 150"), 1.5, 0.003, 0.01),
    BPCO("Exacerbation de BPCO", "Pneumologie", 5, 9, 55, 85, 0.4, 9,
            "BPCO stade III;Tabagisme ancien (40 paquets-années);Hypertension artérielle",
            "Oxygène 1 L/min, salbutamol, ipratropium, prednisolone",
            physio("SPO2 90.5 92", "FR 18 20", "FC 80 92"),
            // Cible de saturation 88–92 % chez l'insuffisant respiratoire chronique (échelle 2 du score NEWS2).
            seuils("SPO2 88 100 85 _", "FR 12 24 9 30"), 1.3, 0.02, 0.05),
    PNEUMOPATHIE("Pneumopathie aiguë communautaire", "Pneumologie", 5, 8, 30, 92, 0.45, 12,
            "Diabète de type 2;Tabagisme;Aucun antécédent notable",
            "Amoxicilline-acide clavulanique, paracétamol",
            physio("T 37.6 38.0", "FR 17 19", "SPO2 94.5 96", "FC 84 92"),
            // La fièvre est la maladie elle-même : on surveille son aggravation, pas sa présence.
            seuils("T _ 38.8 _ 40.5", "SPO2 92 100 88 _", "FR _ 24 _ 30"), 1.2, 0.01, 0.04),
    EMBOLIE_PULMONAIRE("Embolie pulmonaire", "Pneumologie", 4, 7, 30, 85, 0.55, 6,
            "Chirurgie récente;Contraception œstroprogestative;Cancer en cours de traitement;Aucun antécédent notable",
            "Héparine de bas poids moléculaire, relais apixaban",
            physio("FC 84 92", "SPO2 94.5 96", "FR 17 19"),
            seuils("FC _ 110 _ 140", "SPO2 92 100 88 _", "FR _ 24 _ 30"), 1.3, 0.01, 0.04),
    SEPSIS("Sepsis d'origine urinaire", "Infectiologie", 6, 10, 40, 92, 0.5, 8,
            "Diabète de type 2;Lithiase urinaire;Hypertrophie bénigne de la prostate",
            "Céftriaxone, remplissage vasculaire",
            physio("FC 88 96", "T 37.6 38.0", "PAS 118 126", "FR 16 17.5"),
            // Hypotension et respiration rapide sont les signes de gravité (score qSOFA) : seuils resserrés.
            seuils("PAS 105 150 95 180", "PAD 55 _ 40 _", "FC _ 115 _ 140", "T _ 39 35.1 40.5", "FR _ 22 _ 26"), 1.5, 0.03, 0.07),
    AVC_ISCHEMIQUE("Accident vasculaire cérébral ischémique", "Neurologie", 7, 12, 50, 92, 0.5, 8,
            "Hypertension artérielle;Fibrillation atriale;Dyslipidémie;Tabagisme",
            "Aspirine, atorvastatine, surveillance neurologique horaire",
            physio("PAS 142 152", "FC 68 80"),
            // Hypertension permise à la phase aiguë (perfusion du cerveau) : on n'alerte qu'au-delà de 185/110.
            seuils("PAS 110 185 95 220", "PAD _ 110 _ 120"), 1.2, 0.03, 0.03),
    COLECTOMIE("Suites de colectomie pour cancer du côlon", "Chirurgie digestive", 6, 10, 45, 88, 0.45, 8,
            "Cancer du côlon;Hypertension artérielle;Aucun antécédent notable",
            "Antalgiques (paracétamol, néfopam), anticoagulant préventif",
            physio("FC 72 84", "T 36.8 37.3"), seuils(), 1.0, 0.005, 0.02),
    PROTHESE_HANCHE("Prothèse totale de hanche", "Orthopédie", 3, 5, 60, 92, 0.6, 8,
            "Coxarthrose;Hypertension artérielle;Ostéoporose",
            "Antalgiques, enoxaparine préventive",
            physio("FC 70 82", "PAS 114 126"), seuils(), 0.8, 0.002, 0.01),
    HEMORRAGIE_DIGESTIVE("Hémorragie digestive haute", "Gastro-entérologie", 4, 7, 40, 90, 0.35, 6,
            "Ulcère gastrique;Prise d'anti-inflammatoires;Cirrhose alcoolique",
            "Ésoméprazole en continu, transfusion si besoin",
            physio("FC 82 90", "PAS 112 122"),
            // Une tachycardie qui monte est le premier signe d'un nouveau saignement : seuils plus serrés.
            seuils("FC _ 105 _ 125", "PAS 100 _ 90 _"), 1.4, 0.03, 0.06),
    ACIDOCETOSE("Acidocétose diabétique", "Endocrinologie", 3, 5, 18, 45, 0.5, 4,
            "Diabète de type 1;Aucune complication connue",
            "Insuline intraveineuse, réhydratation, potassium",
            physio("FR 19 21", "FC 85 94"),
            // Respiration ample et rapide (Kussmaul) attendue tant que l'acidose n'est pas corrigée.
            seuils("FR 12 25 9 32", "FC _ 115 _ 140"), 1.2, 0.002, 0.02),
    TRAUMATISME_CRANIEN("Traumatisme crânien, surveillance", "Neurochirurgie", 2, 3, 18, 90, 0.35, 5,
            "Chute;Accident de la voie publique;Prise d'anticoagulant",
            "Surveillance neurologique, paracétamol",
            physio("FC 66 80", "PAS 114 126"),
            // Bradycardie avec hypertension (réflexe de Cushing) : signe d'hypertension intracrânienne.
            seuils("FC 55 _ 45 _", "PAS _ 160 _ 180"), 1.0, 0.005, 0.03),
    ASTHME_AIGU("Asthme aigu grave", "Pneumologie", 3, 5, 18, 50, 0.6, 4,
            "Asthme allergique;Rhinite allergique",
            "Salbutamol en nébulisation, corticoïdes",
            physio("FR 17 19", "FC 86 94", "SPO2 95.5 97"),
            seuils("SPO2 94 100 90 _", "FR _ 24 _ 30", "FC _ 120 _ 140"), 1.3, 0.003, 0.03),
    INSUFFISANCE_RENALE("Insuffisance rénale aiguë", "Néphrologie", 5, 10, 55, 92, 0.45, 5,
            "Insuffisance rénale chronique;Hypertension artérielle;Diabète de type 2",
            "Réhydratation, arrêt des néphrotoxiques",
            physio("PAS 128 140", "FC 70 84"),
            seuils("PAS _ 165 _ 190", "PAD _ 100 _ 120"), 1.1, 0.02, 0.04),
    /** Code inconnu du poste (SIH plus récent) : seuils par défaut, rien de particulier. */
    AUTRE("Autre motif", "Médecine", 3, 7, 18, 95, 0.5, 0, "", "", physio(), seuils(), 1.0, 0, 0),

    // ---- Réanimation : sources des seuils dans docs/seuils.md
    CHOC_SEPTIQUE(UniteSoins.REA, "Choc septique", "Réanimation", 6, 12, 35, 90, 0.42, 10,
            "Diabète de type 2;Cancer en cours de traitement;Cirrhose;Aucun antécédent notable",
            "Noradrénaline, remplissage vasculaire, pipéracilline-tazobactam",
            physio("FC 94 104", "PAS 106 114", "T 37.4 38.0", "FR 17 20", "SPO2 97 98.5"),
            // Sous noradrénaline, l'objectif est une pression moyenne de 65 : 90/52 y correspond.
            seuils("PAS 90 140 80 _", "PAD 52 _ 40 _", "FC _ 120 _ 140", "T _ 38.8 _ 40.5", "FR _ 25 _ 30"), 1.5, 0.25, 0),
    SDRA(UniteSoins.REA, "Syndrome de détresse respiratoire aiguë, ventilation invasive", "Réanimation", 8, 15, 30, 85, 0.4, 8,
            "Pneumopathie virale;Tabagisme;Obésité;Aucun antécédent notable",
            "Ventilation protectrice, curarisation, décubitus ventral",
            physio("SPO2 91.5 93.5", "FR 22 26", "FC 84 96"),
            // Ventilation protectrice : saturation visée 88–95 %, fréquence du respirateur jusqu'à 35/min.
            seuils("SPO2 88 100 85 _", "FR 12 30 9 35", "FC _ 115 _ 140"), 1.4, 0.25, 0),
    ARRET_CARDIAQUE_RECUPERE(UniteSoins.REA, "Suites d'arrêt cardiaque réanimé", "Réanimation", 4, 9, 40, 85, 0.35, 6,
            "Cardiopathie ischémique;Hypertension artérielle;Tabagisme",
            "Sédation, contrôle de la température, noradrénaline",
            physio("T 36.5 36.8", "SPO2 97 98.5", "PAS 112 122", "FC 70 82", "FR 15 17"),
            // Le cerveau qui vient de souffrir ne supporte pas la fièvre : 37,5 °C au plus.
            seuils("T _ 37.5 _ _", "SPO2 94 100 _ _"), 1.3, 0.35, 0),
    CHOC_CARDIOGENIQUE(UniteSoins.REA, "Choc cardiogénique", "Réanimation", 5, 10, 50, 88, 0.35, 6,
            "Infarctus du myocarde;Insuffisance cardiaque chronique;Diabète de type 2",
            "Dobutamine, noradrénaline, furosémide",
            physio("PAS 104 112", "FC 88 100", "SPO2 94 96", "FR 17 20"),
            seuils("PAS 90 140 80 _", "PAD 52 _ 40 _", "FC _ 115 _ 140", "SPO2 92 100 88 _", "FR _ 25 _ 30"), 1.5, 0.3, 0),
    TRAUMATISME_CRANIEN_GRAVE(UniteSoins.REA, "Traumatisme crânien grave", "Réanimation", 7, 14, 18, 80, 0.28, 6,
            "Accident de la voie publique;Chute;Aucun antécédent notable",
            "Sédation, osmothérapie, noradrénaline",
            physio("PAS 134 142", "FC 66 78"),
            // Une tension trop basse prive le cerveau de sang : on alerte dès 110, plus tôt que chez les autres.
            seuils("PAS 110 160 100 180", "PAD _ 105 _ 120", "FC 55 _ 45 _"), 1.2, 0.15, 0),
    BPCO_VENTILEE(UniteSoins.REA, "Décompensation de BPCO sous ventilation", "Réanimation", 5, 11, 55, 85, 0.4, 7,
            "BPCO stade IV;Tabagisme ancien (50 paquets-années);Oxygène à domicile",
            "Ventilation non invasive, salbutamol, corticoïdes",
            physio("SPO2 90.5 92", "FR 18 21", "FC 84 95"),
            seuils("SPO2 88 100 85 _", "FR 12 25 9 30", "FC _ 110 _ 140"), 1.3, 0.12, 0),
    INTOXICATION(UniteSoins.REA, "Intoxication médicamenteuse avec coma", "Réanimation", 2, 4, 18, 65, 0.6, 6,
            "Dépression;Aucun antécédent notable",
            "Ventilation, surveillance de l'éveil",
            physio("FC 70 82", "PAS 112 122", "FR 15 17"), seuils(), 1.0, 0.02, 0);

    /** Base d'une constante à l'admission : tirée entre {@code min} et {@code max}. */
    public record Base(double min, double max) {}

    /** Écart aux seuils par défaut ; NaN = garder la valeur par défaut, {@link #AUCUN} = pas de seuil critique. */
    public record Ajustement(double min, double max, double critiqueMin, double critiqueMax) {}

    /** Valeur spéciale : supprimer le seuil critique de ce côté. */
    static final double AUCUN = Double.NEGATIVE_INFINITY;

    private final UniteSoins unite;
    private final String libelle;
    private final String service;
    private final int joursMin, joursMax, ageMin, ageMax;
    private final double partFemmes;
    private final int frequence;
    private final List<String> antecedents;
    private final String traitement;
    private final Map<TypeParametre, Base> physiologie;
    private final Map<TypeParametre, Ajustement> ajustements;
    private final double instabilite;
    private final double risqueDeces;
    private final double risqueReanimation;

    Pathologie(String libelle, String service, int joursMin, int joursMax, int ageMin, int ageMax, double partFemmes,
               int frequence, String antecedents, String traitement, Map<TypeParametre, Base> physiologie,
               Map<TypeParametre, Ajustement> ajustements, double instabilite, double risqueDeces,
               double risqueReanimation) {
        this(UniteSoins.USC, libelle, service, joursMin, joursMax, ageMin, ageMax, partFemmes, frequence, antecedents,
                traitement, physiologie, ajustements, instabilite, risqueDeces, risqueReanimation);
    }

    Pathologie(UniteSoins unite, String libelle, String service, int joursMin, int joursMax, int ageMin, int ageMax,
               double partFemmes, int frequence, String antecedents, String traitement, Map<TypeParametre, Base> physiologie,
               Map<TypeParametre, Ajustement> ajustements, double instabilite, double risqueDeces,
               double risqueReanimation) {
        this.unite = unite;
        this.libelle = libelle;
        this.service = service;
        this.joursMin = joursMin;
        this.joursMax = joursMax;
        this.ageMin = ageMin;
        this.ageMax = ageMax;
        this.partFemmes = partFemmes;
        this.frequence = frequence;
        this.antecedents = antecedents.isEmpty() ? List.of() : List.of(antecedents.split(";"));
        this.traitement = traitement;
        this.physiologie = physiologie;
        this.ajustements = ajustements;
        this.instabilite = instabilite;
        this.risqueDeces = risqueDeces;
        this.risqueReanimation = risqueReanimation;
    }

    /** Service où ces patients sont admis directement. */
    public UniteSoins unite() { return unite; }
    public String libelle() { return libelle; }
    public String service() { return service; }
    public int joursMin() { return joursMin; }
    public int joursMax() { return joursMax; }
    public int ageMin() { return ageMin; }
    public int ageMax() { return ageMax; }
    public double partFemmes() { return partFemmes; }
    /** Poids relatif dans le tirage des admissions (0 : jamais tirée). */
    public int frequence() { return frequence; }
    public List<String> antecedents() { return antecedents; }
    public String traitement() { return traitement; }
    /** Base des constantes à l'admission, pour les paramètres que la pathologie modifie. */
    public Map<TypeParametre, Base> physiologie() { return physiologie; }
    public Map<TypeParametre, Ajustement> ajustements() { return ajustements; }
    /** Multiplie la probabilité d'épisodes anormaux du simulateur (1 = patient moyen). */
    public double instabilite() { return instabilite; }
    /** Probabilité que le séjour se termine par un décès. */
    public double risqueDeces() { return risqueDeces; }
    /** Probabilité d'aggravation avec transfert en réanimation. */
    public double risqueReanimation() { return risqueReanimation; }

    /** Pathologie d'après son code ; AUTRE si le code est inconnu ou null. */
    public static Pathologie depuisCode(String code) {
        if (code == null) return AUTRE;
        try {
            return valueOf(code);
        } catch (IllegalArgumentException e) {
            return AUTRE;
        }
    }

    /**
     * Seuils effectifs pour un patient atteint de cette pathologie : les seuils par défaut (configuration), modifiés
     * par les ajustements. Un ajustement qui rendrait un seuil incohérent (critique à l'intérieur de la plage) est
     * borné à la plage plutôt que refusé : la surveillance ne doit jamais s'arrêter pour une erreur de réglage.
     */
    public Map<TypeParametre, Seuil> seuils(Map<TypeParametre, Seuil> parDefaut) {
        Map<TypeParametre, Seuil> r = new EnumMap<>(TypeParametre.class);
        r.putAll(parDefaut);
        ajustements.forEach((type, a) -> {
            Seuil s = parDefaut.get(type);
            if (s == null) return;   // paramètre non surveillé dans cette configuration
            double min = Double.isNaN(a.min()) ? s.min() : a.min();
            double max = Double.isNaN(a.max()) ? s.max() : a.max();
            if (min > max) return;
            double cMin = Double.isNaN(a.critiqueMin()) ? s.critiqueMin() : a.critiqueMin() == AUCUN ? Double.NaN : a.critiqueMin();
            double cMax = Double.isNaN(a.critiqueMax()) ? s.critiqueMax() : a.critiqueMax() == AUCUN ? Double.NaN : a.critiqueMax();
            if (!Double.isNaN(cMin)) cMin = Math.min(cMin, min);
            if (!Double.isNaN(cMax)) cMax = Math.max(cMax, max);
            r.put(type, new Seuil(type, min, max, cMin, cMax));
        });
        return Collections.unmodifiableMap(r);
    }

    // ------------------------------------------------------------------ notation compacte

    static TypeParametre type(String abreviation) {
        return switch (abreviation.toUpperCase(Locale.ROOT)) {
            case "FC" -> TypeParametre.FREQUENCE_CARDIAQUE;
            case "SPO2" -> TypeParametre.SATURATION_OXYGENE;
            case "PAS" -> TypeParametre.PRESSION_SYSTOLIQUE;
            case "PAD" -> TypeParametre.PRESSION_DIASTOLIQUE;
            case "FR" -> TypeParametre.FREQUENCE_RESPIRATOIRE;
            case "T" -> TypeParametre.TEMPERATURE;
            default -> throw new IllegalArgumentException("paramètre inconnu : " + abreviation);
        };
    }

    private static Map<TypeParametre, Base> physio(String... lignes) {
        Map<TypeParametre, Base> r = new EnumMap<>(TypeParametre.class);
        for (String l : lignes) {
            String[] p = l.trim().split("\\s+");
            r.put(type(p[0]), new Base(Double.parseDouble(p[1]), Double.parseDouble(p[2])));
        }
        return Collections.unmodifiableMap(r);
    }

    private static Map<TypeParametre, Ajustement> seuils(String... lignes) {
        Map<TypeParametre, Ajustement> r = new EnumMap<>(TypeParametre.class);
        for (String l : lignes) {
            String[] p = l.trim().split("\\s+");
            r.put(type(p[0]), new Ajustement(valeur(p[1]), valeur(p[2]), valeur(p[3]), valeur(p[4])));
        }
        return Collections.unmodifiableMap(r);
    }

    private static double valeur(String s) {
        return switch (s) {
            case "_" -> Double.NaN;
            case "-" -> AUCUN;
            default -> Double.parseDouble(s);
        };
    }
}
