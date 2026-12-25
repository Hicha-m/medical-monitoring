package com.medmon.reception;

import com.medmon.protocole.NumeroMessage;

import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Compte les mesures perdues entre chaque moniteur et le poste, d'après les trous dans les numéros de séquence
 * (protocole v2, ADR 0032). Une reconnexion ne remet rien à zéro : c'est le trou qu'elle laisse qui est compté.
 * En mémoire seulement : après un redémarrage du poste, le premier numéro reçu sert de point de départ.
 * Thread-safe (deux connexions du même moniteur peuvent se chevaucher un instant).
 */
public final class SuiviSequences {
    /** Un écart plus grand que la moitié du cycle est un numéro déjà passé (doublon, retard), pas une perte. */
    private static final long DEMI_CYCLE = NumeroMessage.MAX / 2;

    /**
     * Qualité de la liaison d'un moniteur, depuis qu'il suit son patient actuel.
     *
     * @param dernierePerte heure à laquelle le poste a constaté la dernière perte (null : aucune)
     */
    public record Liaison(String appareilId, String patientId, long recues, long perdues, Instant dernierePerte) {}

    /** Verrou = l'objet lui-même : quelques additions, jamais d'entrée-sortie (n'épingle pas les threads virtuels). */
    private static final class Etat {
        private NumeroMessage dernier;
        private long demarragePrecedent = -1;
        private String patientId;
        private long recues;
        private long perdues;
        private Instant dernierePerte;
        private Instant derniereMesure = Instant.MIN;
    }

    /** Sans TLS mutuel, n'importe quel identifiant peut être annoncé : au-delà, les nouveaux ne sont plus suivis. */
    private static final int MAX_MONITEURS = 20_000;

    private final Map<String, Etat> etats = new ConcurrentHashMap<>();
    private final AtomicLong total = new AtomicLong();

    /** Note le numéro d'un message arrivé, qu'il soit ensuite accepté ou refusé ; renvoie le nombre de messages manquants. */
    long arrivee(String appareilId, NumeroMessage n, Instant maintenant) {
        if (etats.size() >= MAX_MONITEURS && !etats.containsKey(appareilId)) return 0;
        Etat e = etats.computeIfAbsent(appareilId, k -> new Etat());
        long manquants;
        synchronized (e) {
            if (e.dernier == null) {
                manquants = 0;
            } else if (n.demarrage() == e.dernier.demarrage()) {
                long ecart = n.ecartDepuis(e.dernier);
                if (ecart == 0 || ecart > DEMI_CYCLE) return 0;
                manquants = ecart - 1;
            } else if (n.demarrage() == e.demarragePrecedent) {
                return 0;   // reste de l'ancienne connexion, lu après le redémarrage du moniteur
            } else {
                e.demarragePrecedent = e.dernier.demarrage();
                manquants = n.sequence() - 1L;   // moniteur redémarré : il a compté depuis 1
            }
            e.dernier = n;
            if (manquants > 0) {
                e.perdues += manquants;
                e.dernierePerte = maintenant;
            }
        }
        total.addAndGet(manquants);
        return manquants;
    }

    /** Une mesure acceptée. Un nouveau patient branché sur ce moniteur repart de zéro. */
    void acceptee(String appareilId, String patientId, Instant maintenant) {
        Etat e = etats.get(appareilId);
        if (e == null) return;   // moniteur qui ne numérote pas (v1)
        synchronized (e) {
            if (!patientId.equals(e.patientId)) {
                e.patientId = patientId;
                e.recues = 0;
                e.perdues = 0;
                e.dernierePerte = null;
            }
            e.recues++;
            e.derniereMesure = maintenant;
        }
    }

    /** Messages perdus par tous les moniteurs depuis le lancement du poste. */
    public long totalPerdues() { return total.get(); }

    /** Liaison d'un moniteur ; vide s'il n'a encore rien envoyé de numéroté. */
    public Optional<Liaison> deLAppareil(String appareilId) {
        return Optional.ofNullable(etats.get(appareilId)).map(e -> copie(appareilId, e));
    }

    /** Liaison du moniteur qui suit ce patient (le dernier à avoir parlé pour lui, après un transfert). */
    public Optional<Liaison> duPatient(String patientId) {
        record Candidat(Liaison liaison, Instant derniereMesure) {}
        return etats.entrySet().stream().map(x -> {
            synchronized (x.getValue()) {
                return new Candidat(copie(x.getKey(), x.getValue()), x.getValue().derniereMesure);
            }
        }).filter(c -> patientId.equals(c.liaison().patientId()))
                .max(Comparator.comparing(Candidat::derniereMesure)).map(Candidat::liaison);
    }

    private static Liaison copie(String appareilId, Etat e) {
        synchronized (e) {
            return new Liaison(appareilId, e.patientId, e.recues, e.perdues, e.dernierePerte);
        }
    }
}
