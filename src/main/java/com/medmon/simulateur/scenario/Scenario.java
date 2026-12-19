package com.medmon.simulateur.scenario;

import java.util.List;

/**
 * Scénario lu par {@link LangageScenario} : une suite d'étapes datées depuis le lancement.
 *
 * @param id          identifiant (nom du fichier sans extension, ou « commande »)
 * @param titre       titre affiché
 * @param categorie   famille (urgence, degradation, fausse-alerte, panne, securite...)
 * @param description ce que le scénario simule
 * @param attendu     ce que le poste de surveillance doit montrer (sert de critère de test)
 * @param etapes      étapes triées par instant
 * @param texte       texte source, pour le réafficher dans l'éditeur
 */
public record Scenario(String id, String titre, String categorie, String description, String attendu,
                       List<Etape> etapes, String texte) {

    public Scenario {
        etapes = List.copyOf(etapes);
    }

    /**
     * Durée totale (ms) : fin de la dernière étape, rampes comprises (« 0 FC 110 en 25m » dure 25 min),
     * coupure réseau temporaire comprise.
     */
    public long dureeMs() {
        long fin = 0;
        for (Etape e : etapes) fin = Math.max(fin, e.instantMs() + e.action().dureeMs());
        return fin;
    }

    /** Une étape : à {@code instantMs} après le lancement, appliquer {@code action}. {@code ligne} : ligne du texte source. */
    public record Etape(long instantMs, Action action, int ligne) {}
}
