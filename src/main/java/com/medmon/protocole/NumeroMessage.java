package com.medmon.protocole;

/**
 * Numéro d'un message (protocole v2) : le poste compte les trous pour savoir combien de mesures il n'a pas reçues.
 *
 * @param demarrage heure d'allumage du moniteur (epoch ms) : distingue un moniteur redémarré, qui repart de 1,
 *                  d'un moniteur dont des messages se sont perdus
 * @param sequence  de 1 à {@link #MAX}, puis de nouveau 1 ; un seul compteur par moniteur, tous paramètres confondus
 */
public record NumeroMessage(long demarrage, int sequence) {
    /** 2 147 483 647 : environ 30 ans pour un moniteur à 2,3 mesures par seconde. */
    public static final int MAX = Integer.MAX_VALUE;

    public NumeroMessage {
        if (demarrage < 0) throw new IllegalArgumentException("démarrage négatif");
        if (sequence < 1) throw new IllegalArgumentException("numéro de séquence hors de 1.." + MAX);
    }

    /** Numéro {@code n} messages plus loin ; après {@link #MAX} on revient à 1. */
    public NumeroMessage plus(long n) {
        return new NumeroMessage(demarrage, (int) Math.floorMod(sequence - 1L + n, (long) MAX) + 1);
    }

    /** Nombre de pas de {@code precedent} à ce numéro, retour à 1 compris (0 : le même ; même démarrage supposé). */
    public long ecartDepuis(NumeroMessage precedent) {
        return Math.floorMod((long) sequence - precedent.sequence, (long) MAX);
    }
}
