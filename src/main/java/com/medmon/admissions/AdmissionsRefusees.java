package com.medmon.admissions;

import com.medmon.patients.Sejour;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admissions et transferts refusés parce que le lit est occupé (ADR 0030), dans l'ordre d'arrivée. En mémoire seulement :
 * après un redémarrage du poste, le recensement du SIH les renvoie. Thread-safe.
 */
final class AdmissionsRefusees {
    /**
     * @param depuis premier refus dans ce lit
     * @param note   déjà écrit au journal d'audit (pas encore pendant un recensement : l'occupant peut se révéler parti)
     */
    record Refus(Sejour sejour, Instant depuis, boolean note) {}

    private final Map<String, Refus> parSejour = new LinkedHashMap<>();

    synchronized void ajouter(Refus r) { parSejour.put(r.sejour().id(), r); }

    synchronized Refus retirer(String sejourId) { return parSejour.remove(sejourId); }

    synchronized Refus de(String sejourId) { return parSejour.get(sejourId); }

    synchronized boolean vide() { return parSejour.isEmpty(); }

    synchronized List<Refus> liste() { return List.copyOf(parSejour.values()); }
}
