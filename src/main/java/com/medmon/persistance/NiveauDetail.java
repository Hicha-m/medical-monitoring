package com.medmon.persistance;

/**
 * Les trois niveaux de détail des mesures conservées (ADR 0016), du plus fin au plus résumé :
 * plus une donnée vieillit, moins elle est précise, et moins elle prend de place.
 */
public enum NiveauDetail {
    /**
     * Chaque mesure reçue, rangée par blocs d'une minute (table {@code mesure_bloc}, ADR 0018). Les mesures des deux
     * ou trois dernières minutes attendent dans la table {@code mesure} avant d'être rangées.
     */
    BRUTES("mesure_bloc", "debut"),
    /** Min, max, moyenne et nombre par patient, paramètre et minute (table {@code mesure_minute}). */
    MINUTE("mesure_minute", "minute"),
    /** Même résumé par heure (table {@code mesure_heure}) : 60 fois moins de lignes que par minute. */
    HEURE("mesure_heure", "heure");

    private final String table;
    private final String colonneTemps;

    NiveauDetail(String table, String colonneTemps) {
        this.table = table;
        this.colonneTemps = colonneTemps;
    }

    public String table() { return table; }

    public String colonneTemps() { return colonneTemps; }
}
