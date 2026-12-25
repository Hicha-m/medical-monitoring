package com.medmon.simulateur;

import com.medmon.modele.TypeOnde;

import java.util.Random;

/**
 * Courbes ECG et pouls d'un patient simulé, calées sur sa fréquence cardiaque : le nombre de battements dessinés
 * est celui que le moniteur affiche en chiffres. Un battement est une somme de gaussiennes (ondes P, Q, R, S, T), comme
 * dans le modèle ECGSYN de McSharry et al. (2003), en plus simple. L'onde de pouls arrive environ 0,2 s après le QRS.
 * <p>
 * Cas dessinés : rythme normal, lent ou rapide, fibrillation atriale (battements irréguliers, pas d'onde P) et
 * arrêt cardiaque (tracé plat). Les autres troubles du rythme ne le sont pas. Utilisé par un seul thread.
 */
final class GenerateurOndes {
    static final int PAS_ECG_MS = 8, PAS_POULS_MS = 16;
    /** En dessous, le cœur est considéré arrêté : tracé plat. */
    private static final double FC_ARRET = 5;
    private static final double RETARD_POULS_S = 0.2;

    private final Random aleatoire;
    /** Temps simulé, en secondes ; l'origine n'a pas de sens, seuls les écarts comptent. */
    private double t;
    /** Instants des trois derniers QRS, du plus récent au plus ancien, et du prochain (infini : cœur arrêté). */
    private final double[] passes = {-100, -100, -100};
    private double prochain = 0.3;
    /** Contraction des ondes quand le cœur accélère (racine de l'intervalle, comme la formule de Bazett). */
    private double serre = 1;

    GenerateurOndes(Random aleatoire) { this.aleatoire = aleatoire; }

    /** Courbes d'un même intervalle de temps. */
    record Morceau(byte[] ecg, byte[] pouls) {
        byte[] de(TypeOnde type) { return type == TypeOnde.ECG ? ecg : pouls; }
    }

    /**
     * Avance de {@code pas} × 16 ms.
     *
     * @param fc          fréquence cardiaque affichée, en battements par minute
     * @param systolique  pression systolique en mmHg (NaN si inconnue) : l'onde de pouls s'aplatit quand elle chute
     * @param irregulier  fibrillation atriale
     */
    Morceau avancer(int pas, double fc, double systolique, boolean irregulier) {
        byte[] ecg = new byte[pas * 2], pouls = new byte[pas];
        double force = Double.isNaN(systolique) ? 1 : Math.max(0.15, Math.min(1, (systolique - 30) / 80));
        for (int i = 0; i < ecg.length; i++) {
            battre(fc, irregulier);
            ecg[i] = octet(128 + ecg(irregulier) / 0.02);
            if (i % 2 == 0) pouls[i / 2] = octet(20 + 190 * force * pouls());
            t += PAS_ECG_MS / 1000.0;
        }
        return new Morceau(ecg, pouls);
    }

    private void battre(double fc, boolean irregulier) {
        boolean arret = !(fc >= FC_ARRET);
        if (arret) {
            // Un battement déjà commencé (onde P dessinée) va au bout, le suivant n'arrive pas.
            if (prochain - t > 0.25) prochain = Double.POSITIVE_INFINITY;
        } else {
            double intervalle = 60 / fc;
            if (Double.isInfinite(prochain)) prochain = t + 0.3;
            // La fréquence a beaucoup monté : ne pas attendre la fin d'un très long intervalle.
            else if (prochain - passes[0] > 2 * intervalle) prochain = Math.min(prochain, Math.max(t + 0.25, passes[0] + intervalle));
        }
        if (t < prochain) return;
        passes[2] = passes[1];
        passes[1] = passes[0];
        passes[0] = prochain;
        if (arret) {
            prochain = Double.POSITIVE_INFINITY;
            return;
        }
        double ecart = irregulier ? 0.2 * (2 * aleatoire.nextDouble() - 1) : 0.02 * (2 * aleatoire.nextDouble() - 1);
        prochain += 60 / fc * (1 + ecart);
        serre = Math.max(0.5, Math.min(1.15, Math.sqrt(60 / fc)));
    }

    /** ECG en millivolts. */
    private double ecg(boolean irregulier) {
        double mv = 0.01 * aleatoire.nextGaussian() + 0.04 * Math.sin(2 * Math.PI * 0.25 * t);   // bruit et respiration
        if (irregulier) mv += 0.05 * Math.sin(2 * Math.PI * 6.3 * t) + 0.03 * Math.sin(2 * Math.PI * 7.9 * t);
        mv += battement(t - passes[0], irregulier) + battement(t - passes[1], irregulier);
        return Double.isInfinite(prochain) ? mv : mv + battement(t - prochain, irregulier);
    }

    private double battement(double d, boolean sansP) {
        if (d < -0.4 || d > 0.8) return 0;
        return (sansP ? 0 : bosse(d, -0.17 * serre, 0.022 * serre, 0.14))
                + bosse(d, -0.026, 0.008, -0.12) + bosse(d, 0, 0.010, 1.15) + bosse(d, 0.028, 0.009, -0.25)
                + bosse(d, 0.29 * serre, 0.045 * serre, 0.28);
    }

    private static double bosse(double d, double centre, double largeur, double hauteur) {
        double x = (d - centre) / largeur;
        return x * x > 40 ? 0 : hauteur * Math.exp(-x * x / 2);
    }

    /** Onde de pouls entre 0 et environ 1 : montée rapide, descente lente avec le rebond dicrote. */
    private double pouls() {
        double s = 0;
        for (double r : passes) {
            double d = t - r - RETARD_POULS_S;
            if (d <= 0 || d > 2) continue;
            double x = d / (0.13 * serre);
            s += x * x * Math.exp(2 * (1 - x)) + bosse(d, 0.4 * serre, 0.06 * serre, 0.18);
        }
        return s;
    }

    private static byte octet(double v) { return (byte) Math.max(0, Math.min(255, Math.round(v))); }
}
