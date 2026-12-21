package com.medmon.interop;

import com.medmon.modele.TypeParametre;

/**
 * Correspondance entre nos paramètres et les vocabulaires que les autres logiciels de santé comprennent :
 * code LOINC (quoi) et unité UCUM (en quoi). Ce sont ceux du profil « Vital Signs » de FHIR R4.
 */
enum CodesLoinc {
    FC(TypeParametre.FREQUENCE_CARDIAQUE, "8867-4", "Heart rate", "/min"),
    SPO2(TypeParametre.SATURATION_OXYGENE, "2708-6", "Oxygen saturation in Arterial blood", "%"),
    PAS(TypeParametre.PRESSION_SYSTOLIQUE, "8480-6", "Systolic blood pressure", "mm[Hg]"),
    PAD(TypeParametre.PRESSION_DIASTOLIQUE, "8462-4", "Diastolic blood pressure", "mm[Hg]"),
    FR(TypeParametre.FREQUENCE_RESPIRATOIRE, "9279-1", "Respiratory rate", "/min"),
    TEMP(TypeParametre.TEMPERATURE, "8310-5", "Body temperature", "Cel");

    /** Tension : une seule observation à deux composantes (systolique et diastolique). */
    static final String PANNEAU_TENSION = "85354-9";
    /** Précise que la saturation vient d'un oxymètre de pouls ; ajouté au code 2708-6 exigé par le profil. */
    static final String OXYMETRIE_POULS = "59408-5";

    final TypeParametre type;
    final String code;
    final String nom;
    final String ucum;

    CodesLoinc(TypeParametre type, String code, String nom, String ucum) {
        this.type = type;
        this.code = code;
        this.nom = nom;
        this.ucum = ucum;
    }

    static CodesLoinc de(TypeParametre t) {
        for (CodesLoinc c : values()) if (c.type == t) return c;
        throw new IllegalArgumentException("paramètre sans code LOINC : " + t);
    }

    /** Position d'une valeur par rapport aux seuils du patient : N, H, L, HH, LL (mêmes codes en HL7 v2 et en FHIR). */
    static String interpretation(com.medmon.modele.Seuil s, double v) {
        if (s == null || !s.estHorsPlage(v)) return "N";
        String sens = v < s.min() ? "L" : "H";
        return s.gravite(v) == com.medmon.modele.Gravite.CRITIQUE ? sens + sens : sens;
    }
}
