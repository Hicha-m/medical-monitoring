package com.medmon.reception;

import com.medmon.modele.Mesure;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Contrôles de vraisemblance appliqués à chaque mesure reçue, après le décodage et la vérification du
 * certificat de l'appareil. Le TLS mutuel prouve <em>qui</em> parle ; ces contrôles bornent <em>ce qu'il peut
 * dire</em>, pour qu'un appareil défaillant ou volé ne puisse ni fausser les alertes ni saturer le serveur.
 * <ul>
 *   <li><b>Horloge</b> : le moteur d'alertes suit l'horodatage des mesures. Une mesure datée du futur ou d'il y a
 *       longtemps pourrait fermer une alerte en cours ou la retarder : elle est refusée.</li>
 *   <li><b>Plage physiologique</b> : une valeur impossible (FC de 900 bpm, négative) est une panne de capteur ou une
 *       injection, jamais une mesure ; elle ne doit ni déclencher d'alerte ni polluer l'historique.</li>
 *   <li><b>Débit</b> : au-delà de {@code mesuresMaxParSeconde} par connexion (seau à jetons), les mesures sont
 *       jetées : un appareil fou ne peut pas noyer le pipeline ni la base.</li>
 *   <li><b>Appareil → patient</b> : un appareil reste attaché au premier patient (et à la chambre) qu'il annonce.
 *       Un appareil compromis ne peut pas écrire dans le dossier d'un autre patient.</li>
 *   <li><b>Révocation</b> : un appareil perdu ou volé est refusé dès la négociation TLS, même avec un certificat
 *       encore valide.</li>
 * </ul>
 * Thread-safe.
 *
 * @param avanceMaxMs           avance maximale de l'horodatage sur l'horloge du serveur (0 = pas de contrôle)
 * @param retardMaxMs           retard maximal de l'horodatage (0 = pas de contrôle)
 * @param mesuresMaxParSeconde  débit maximal par connexion (0 = illimité)
 * @param verrouillerPatient    attache chaque appareil au premier patient annoncé
 * @param appareilsRevoques     identifiants (CN) refusés
 */
public record ControlesMesures(long avanceMaxMs, long retardMaxMs, int mesuresMaxParSeconde,
                               boolean verrouillerPatient, Set<String> appareilsRevoques) {

    public static final ControlesMesures PAR_DEFAUT = new ControlesMesures(5_000, 30_000, 20, true, Set.of());
    public static final ControlesMesures AUCUN = new ControlesMesures(0, 0, 0, false, Set.of());

    public ControlesMesures {
        appareilsRevoques = Set.copyOf(appareilsRevoques);
    }

    public boolean estRevoque(String appareilId) {
        return appareilId != null && appareilsRevoques.contains(appareilId);
    }

    /** Raison du refus de la mesure, ou vide si elle est acceptée (hors débit et attache, voir {@link Etat}). */
    public Optional<String> verifier(Mesure m, Clock horloge) {
        if (m.valeur() < m.type().plausibleMin() || m.valeur() > m.type().plausibleMax()) {
            return Optional.of("valeur hors plage physiologique (" + m.valeur() + " " + m.type().unite() + ")");
        }
        return verifierHorloge(m.horodatage(), horloge);
    }

    /** Raison du refus d'un horodatage trop éloigné de l'horloge du serveur, ou vide. */
    public Optional<String> verifierHorloge(java.time.Instant horodatage, Clock horloge) {
        long ecart = horodatage.toEpochMilli() - horloge.millis();
        if (avanceMaxMs > 0 && ecart > avanceMaxMs) {
            return Optional.of("horodatage en avance de " + ecart + " ms sur le serveur");
        }
        if (retardMaxMs > 0 && -ecart > retardMaxMs) {
            return Optional.of("horodatage en retard de " + (-ecart) + " ms sur le serveur");
        }
        return Optional.empty();
    }

    /** Attaches appareil → patient, partagées par toutes les connexions (survivent à une reconnexion). */
    public static final class Attaches {
        private final Map<String, String> patientParAppareil = new ConcurrentHashMap<>();
        /** Appareil désigné par le SIH pour chaque patient admis : aucun autre ne peut parler pour lui (ADR 0028). */
        private final Map<String, String> appareilDesigne = new ConcurrentHashMap<>();

        /** Moniteurs annoncés par le SIH pour un patient dont le lit est encore occupé : « appareil|patient|chambre ». */
        private final Set<String> tolerees = ConcurrentHashMap.newKeySet();

        /** Vrai si la mesure est cohérente avec l'attache de son appareil (créée à la première mesure). */
        public boolean coherente(Mesure m) { return coherente(m.appareilId(), m.patientId(), m.chambre()); }

        public boolean coherente(String appareilId, String patientId, String chambre) {
            if (!tolerees.isEmpty() && tolerees.contains(appareilId + "|" + patientId + "|" + chambre)) return true;
            String designe = appareilDesigne.get(patientId);
            if (designe != null && !designe.equals(appareilId)) return false;
            String attendu = patientId + "|" + chambre;
            return patientParAppareil.computeIfAbsent(appareilId, k -> attendu).equals(attendu);
        }

        public int taille() { return patientParAppareil.size(); }

        /**
         * Admission refusée, lit occupé (ADR 0030) : on ne sait pas encore lequel des deux patients est vraiment branché.
         * Le moniteur peut parler pour l'un ou l'autre, sinon le patient réellement présent ne serait plus surveillé.
         */
        public void tolerer(String appareilId, String patientId, String chambre) {
            tolerees.add(appareilId + "|" + patientId + "|" + chambre);
        }

        public void nePlusTolerer(String appareilId, String patientId, String chambre) {
            tolerees.remove(appareilId + "|" + patientId + "|" + chambre);
        }

        /** Patient pour lequel cet appareil parle, ou null s'il est libre. */
        public String patientDe(String appareilId) {
            String attache = patientParAppareil.get(appareilId);
            return attache == null ? null : attache.substring(0, attache.lastIndexOf('|'));
        }

        /**
         * Affectation décidée par le SIH à l'admission (ADR 0017) : l'appareil ne peut plus parler que pour ce patient
         * et cette chambre. Remplace l'attache précédente (nouveau patient dans le lit, appareil changé de lit).
         */
        public void attacher(String appareilId, String patientId, String chambre) {
            patientParAppareil.put(appareilId, patientId + "|" + chambre);
            appareilDesigne.put(patientId, appareilId);
        }

        /** Fin de séjour : l'appareil est libéré s'il était encore attaché à ce patient (sinon rien ne change). */
        public void liberer(String appareilId, String patientId) {
            patientParAppareil.computeIfPresent(appareilId, (k, v) -> v.startsWith(patientId + "|") ? null : v);
            appareilDesigne.remove(patientId, appareilId);
        }
    }

    /**
     * Seau à jetons d'une connexion : {@code debit} jetons par seconde, réserve de {@code debit} jetons
     * (une rafale d'une seconde est tolérée, par exemple après une reconnexion). Une seule connexion = un seul
     * thread : pas de synchronisation.
     */
    public static final class Debit {
        private final int debit;
        private double jetons;
        private long dernierNanos;

        public Debit(int debit) {
            this.debit = debit;
            this.jetons = debit;
            this.dernierNanos = System.nanoTime();
        }

        public boolean accepter() {
            if (debit <= 0) return true;
            long maintenant = System.nanoTime();
            jetons = Math.min(debit, jetons + (maintenant - dernierNanos) * debit / 1e9);
            dernierNanos = maintenant;
            if (jetons < 1) return false;
            jetons--;
            return true;
        }
    }
}
