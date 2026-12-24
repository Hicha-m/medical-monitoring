package com.medmon.reception;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Connexion et dernière mesure de chaque moniteur vu depuis le démarrage du poste, y compris ceux qui se sont
 * déconnectés. Le coût par mesure est de deux écritures volatiles. Thread-safe.
 */
final class SuiviMoniteurs {
    /** Sans TLS mutuel, n'importe quel identifiant peut être annoncé : au-delà, les nouveaux ne sont plus suivis. */
    static final int MAX = 20_000;

    private static final class Suivi {
        private int connexions;
        private Instant depuis;
        private volatile long derniereMesureMs;
        private volatile String dernierPatient;

        /** À la milliseconde, comme la dernière mesure : sinon une mesure reçue aussitôt semble antérieure à la connexion. */
        private static Instant maintenant() { return Instant.ofEpochMilli(System.currentTimeMillis()); }

        synchronized void ouvrir() { if (connexions++ == 0) depuis = maintenant(); }

        synchronized void fermer() { if (--connexions == 0) depuis = maintenant(); }

        synchronized ServeurReception.EtatLiaison etat() {
            return new ServeurReception.EtatLiaison(connexions > 0, depuis,
                    derniereMesureMs == 0 ? null : Instant.ofEpochMilli(derniereMesureMs), dernierPatient);
        }
    }

    private final Map<String, Suivi> parAppareil = new ConcurrentHashMap<>();

    Map<String, ServeurReception.EtatLiaison> etats() {
        Map<String, ServeurReception.EtatLiaison> r = new HashMap<>();
        parAppareil.forEach((id, s) -> r.put(id, s.etat()));
        return r;
    }

    Connexion connexion() { return new Connexion(); }

    /** Moniteurs qui parlent sur une connexion (un seul en service). Utilisée par le seul thread de la connexion. */
    final class Connexion implements AutoCloseable {
        private final Map<String, Suivi> ouverts = new HashMap<>();

        /** Le moniteur est identifié sur cette connexion. */
        void identifier(String appareilId) { suivi(appareilId); }

        /** Une mesure de ce moniteur vient d'être acceptée. */
        void mesure(String appareilId, String patientId) {
            Suivi s = suivi(appareilId);
            if (s == null) return;
            s.dernierPatient = patientId;
            s.derniereMesureMs = System.currentTimeMillis();
        }

        private Suivi suivi(String appareilId) {
            Suivi s = ouverts.get(appareilId);
            if (s != null) return s;
            if (parAppareil.size() >= MAX && !parAppareil.containsKey(appareilId)) return null;
            s = parAppareil.computeIfAbsent(appareilId, k -> new Suivi());
            s.ouvrir();
            ouverts.put(appareilId, s);
            return s;
        }

        @Override
        public void close() { ouverts.values().forEach(Suivi::fermer); }
    }
}
