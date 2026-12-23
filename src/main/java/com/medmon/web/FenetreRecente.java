package com.medmon.web;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Les dernières minutes de mesures de tous les patients, en mémoire, pour remplir le tableau de bord d'un coup.
 *
 * <h2>Pourquoi (docs/performances.md, P-01)</h2>
 * Avant, chaque carte demandait sa dernière minute à la base, paramètre par paramètre : 6 requêtes HTTP et
 * 6 requêtes SQL par patient, ≈ 1 000 requêtes à 170 patients. Le navigateur n'en envoie que 6 à la fois au
 * même serveur (HTTP/1.1) : à 150 ms d'aller-retour, l'écran mettait 12 à 18 s à se remplir.
 * Ici, une seule réponse ({@code GET /api/recentes}) contient toutes les courbes, sans toucher à la base.
 *
 * <h2>Coût</h2>
 * Une entrée de 16 octets (instant + valeur) par mesure gardée : à 1 000 patients, 70 s de FC et SpO2 à 1 Hz
 * et le reste plus lent ≈ 150 000 mesures ≈ 3 Mo. Chaque série est bornée en durée et en nombre de points.
 * Thread-safe : alimentée par le pipeline (plusieurs threads), lue par les requêtes web.
 */
public final class FenetreRecente {
    /** Au-delà, une série n'apprend plus rien à l'écran : la courbe des cartes montre une minute. */
    static final int POINTS_MAX_PAR_SERIE = 1200;

    private final Duration duree;
    private final Map<Cle, Serie> series = new ConcurrentHashMap<>();

    public FenetreRecente(Duration duree) {
        if (duree.isNegative() || duree.isZero()) throw new IllegalArgumentException("durée <= 0");
        this.duree = duree;
    }

    public Duration duree() { return duree; }

    private record Cle(String patientId, TypeParametre type) {}

    /** Une série : identité de l'appareil (la plus récente) et points ordonnés par instant. */
    private static final class Serie {
        final ReentrantLock verrou = new ReentrantLock();   // pas de synchronized : il épinglait les threads virtuels (D-02)
        String appareilId, chambre;
        final ArrayDeque<long[]> points = new ArrayDeque<>();   // {epochMs, Double.doubleToRawLongBits(valeur)}
    }

    /** Ajoute une mesure acceptée ; les points plus vieux que la fenêtre (par rapport à elle) sont oubliés. */
    public void ajouter(Mesure m) {
        Serie s = series.computeIfAbsent(new Cle(m.patientId(), m.type()), k -> new Serie());
        long t = m.horodatage().toEpochMilli();
        long limite = t - duree.toMillis();
        s.verrou.lock();
        try {
            s.appareilId = m.appareilId();
            s.chambre = m.chambre();
            long[] point = {t, Double.doubleToRawLongBits(m.valeur())};
            if (s.points.isEmpty() || s.points.peekLast()[0] <= t) {
                s.points.addLast(point);
            } else {   // mesure en retard (reconnexion) : rare, on reconstruit l'ordre
                List<long[]> tous = new ArrayList<>(s.points);
                tous.add(point);
                tous.sort((a, b) -> Long.compare(a[0], b[0]));
                s.points.clear();
                s.points.addAll(tous);
            }
            while (!s.points.isEmpty() && (s.points.peekFirst()[0] < limite || s.points.size() > POINTS_MAX_PAR_SERIE)) {
                s.points.pollFirst();
            }
        } finally {
            s.verrou.unlock();
        }
    }

    /** Le patient a changé de lit : ses courbes récentes sont servies à sa nouvelle chambre. */
    public void deplacerPatient(String patientId, String chambre, String appareilId) {
        series.forEach((cle, s) -> {
            if (!cle.patientId().equals(patientId)) return;
            s.verrou.lock();
            try {
                s.chambre = chambre;
                if (appareilId != null) s.appareilId = appareilId;
            } finally {
                s.verrou.unlock();
            }
        });
    }

    /** Oublie les séries des patients absents de {@code gardes} (sortis) : appelé à chaque lecture. */
    private void garderSeulement(Set<String> gardes) {
        series.keySet().removeIf(k -> !gardes.contains(k.patientId()));
    }

    /**
     * JSON compact de toutes les séries depuis {@code depuis} :
     * {@code [{"patientId","chambre","appareilId","type","libelle","unite","t0":ms,"dt":[écarts ms],"v":[valeurs]}]}.
     * Les instants sont codés en écarts au point précédent (3 à 4 chiffres au lieu de 13) : à 170 patients,
     * ≈ 9 octets par point au lieu de ≈ 170 pour une liste de mesures complètes.
     *
     * @param patients patients à inclure (en cours de surveillance) ; null = tous
     */
    public String json(Instant depuis, Collection<String> patients) {
        Objects.requireNonNull(depuis, "depuis");
        if (patients != null) garderSeulement(Set.copyOf(patients));
        long debut = depuis.toEpochMilli();
        StringBuilder sb = new StringBuilder(4096).append('[');
        boolean premiere = true;
        for (Map.Entry<Cle, Serie> e : series.entrySet()) {
            Serie s = e.getValue();
            StringBuilder dt = new StringBuilder(), v = new StringBuilder();
            long t0 = -1, precedent = 0;
            String appareil, chambre;
            s.verrou.lock();
            try {
                appareil = s.appareilId;
                chambre = s.chambre;
                for (long[] p : s.points) {
                    if (p[0] < debut) continue;
                    if (t0 < 0) { t0 = p[0]; precedent = p[0]; } else { dt.append(dt.isEmpty() ? "" : ",").append(p[0] - precedent); precedent = p[0]; }
                    v.append(v.isEmpty() ? "" : ",").append(Json.nombre(Math.round(Double.longBitsToDouble(p[1]) * 10) / 10.0));
                }
            } finally {
                s.verrou.unlock();
            }
            if (t0 < 0) continue;
            TypeParametre type = e.getKey().type();
            if (!premiere) sb.append(',');
            premiere = false;
            sb.append("{\"patientId\":").append(Json.texte(e.getKey().patientId()))
              .append(",\"chambre\":").append(Json.texte(chambre))
              .append(",\"appareilId\":").append(Json.texte(appareil))
              .append(",\"type\":").append(Json.texte(type.name()))
              .append(",\"libelle\":").append(Json.texte(type.libelle()))
              .append(",\"unite\":").append(Json.texte(type.unite()))
              .append(",\"t0\":").append(t0)
              .append(",\"dt\":[").append(dt).append("],\"v\":[").append(v).append("]}");
        }
        return sb.append(']').toString();
    }

    /** Nombre total de points gardés (suivi de la mémoire, tests). */
    public int points() {
        int n = 0;
        for (Serie s : series.values()) {
            s.verrou.lock();
            try { n += s.points.size(); } finally { s.verrou.unlock(); }
        }
        return n;
    }
}
