package com.medmon.simulateur;

import com.medmon.modele.TypeParametre;

import java.util.Random;

/**
 * Pression diastolique liée à la systolique du même brassard : elle en suit les épisodes (poussée hypertensive,
 * hypotension) et reste toujours inférieure d'au moins 20 mmHg. Doit être appelée juste après la systolique,
 * dans la même mesure du brassard.
 */
public final class GenerateurDiastolique implements GenerateurParametre {
    private final GenerateurVital systolique;
    private final Random aleatoire;
    /** Rapport diastolique / systolique propre au patient (≈ 0,6 chez l'adulte). */
    private final double rapport;

    public GenerateurDiastolique(GenerateurVital systolique, Random aleatoire) {
        this.systolique = systolique;
        this.aleatoire = aleatoire;
        this.rapport = 0.58 + aleatoire.nextDouble() * 0.08;
    }

    @Override public TypeParametre type() { return TypeParametre.PRESSION_DIASTOLIQUE; }

    @Override public EtatPatient etat() { return systolique.etat(); }

    @Override
    public double suivante() {
        double pas = systolique.derniere();
        double v = pas * rapport + (aleatoire.nextDouble() * 4 - 2);
        return Math.max(25, Math.min(pas - 20, v));
    }
}
