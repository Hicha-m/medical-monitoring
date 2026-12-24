package com.medmon.modele;

/** Courbes continues d'un moniteur (F-07). Elles s'affichent en direct et ne sont jamais enregistrées (ADR 0035). */
public enum TypeOnde {
    /** Électrocardiogramme, dérivation II. Octet 128 = 0 mV, un pas = 0,02 mV. */
    ECG,
    /** Onde de pouls de l'oxymètre (pléthysmographie), sans unité : 0 à 255. */
    POULS
}
