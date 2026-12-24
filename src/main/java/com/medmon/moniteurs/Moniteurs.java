package com.medmon.moniteurs;

import com.medmon.admissions.RegistreSejours;
import com.medmon.modele.Alerte;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Sejour;
import com.medmon.reception.ServeurReception;
import com.medmon.traitement.MoteurAlertes;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Liste des moniteurs et de leur état (F-04, ADR 0031). Rien n'est stocké : l'état est déduit, à chaque demande, des
 * affectations du SIH, des connexions et des pertes de signal déjà suivies par le poste. Il ne peut donc pas les contredire.
 */
public final class Moniteurs {
    /** Temps laissé à un moniteur pour se relier et envoyer sa première mesure après une affectation. */
    static final Duration MISE_EN_ROUTE = Duration.ofSeconds(60);
    /** Relié depuis plus longtemps que cela sans aucune mesure : l'appareil est figé. */
    static final Duration SILENCE_MAX = Duration.ofSeconds(15);

    private final RegistreSejours registre;
    private final ServeurReception reception;
    private final MoteurAlertes moteur;
    private final Clock horloge;

    public Moniteurs(RegistreSejours registre, ServeurReception reception, MoteurAlertes moteur, Clock horloge) {
        this.registre = Objects.requireNonNull(registre, "registre");
        this.reception = Objects.requireNonNull(reception, "reception");
        this.moteur = Objects.requireNonNull(moteur, "moteur");
        this.horloge = Objects.requireNonNull(horloge, "horloge");
    }

    /** Tous les moniteurs connus : déjà affectés à un patient, ou vus sur le réseau. Triés par chambre. */
    public List<Moniteur> liste() {
        Instant maintenant = horloge.instant();
        var places = registre.moniteurs();
        var liaisons = reception.etatsLiaisons();
        Map<String, Sejour> parAppareil = new HashMap<>();
        for (Sejour s : registre.enCours()) if (s.appareilId() != null) parAppareil.put(s.appareilId(), s);
        // Lit occupé (ADR 0030) : deux patients pour un moniteur. On montre celui dont il envoie vraiment les mesures.
        Set<String> enAttente = new HashSet<>();
        for (Sejour s : registre.enAttenteDeLit()) {
            var liaison = s.appareilId() == null ? null : liaisons.get(s.appareilId());
            if (liaison == null || !s.patient().ipp().equals(liaison.dernierPatient())) continue;
            parAppareil.put(s.appareilId(), s);
            enAttente.add(s.appareilId());
        }
        Map<String, Set<TypeParametre>> pertes = moteur.alertesActives().stream()
                .filter(a -> a.niveau() == NiveauAlerte.SIGNAL_PERDU)
                .collect(Collectors.groupingBy(Alerte::patientId,
                        Collectors.mapping(Alerte::type, Collectors.toCollection(() -> EnumSet.noneOf(TypeParametre.class)))));

        Set<String> ids = new TreeSet<>(places.keySet());
        ids.addAll(liaisons.keySet());
        ids.addAll(parAppareil.keySet());
        List<Moniteur> r = new ArrayList<>(ids.size());
        for (String id : ids) {
            Sejour s = parAppareil.get(id);
            var place = places.get(id);
            var liaison = liaisons.get(id);
            String ipp = s != null ? s.patient().ipp() : reception.attaches().patientDe(id);
            var etat = etat(ipp, place == null ? null : place.depuis(), liaison, pertes.getOrDefault(ipp, Set.of()),
                    reception.estRevoque(id), maintenant);
            r.add(new Moniteur(id, etat.etat(), etat.detail() == null && enAttente.contains(id)
                    ? "Lit à libérer : ancien patient pas encore sorti" : etat.detail(),
                    s != null ? s.unite() : place == null ? null : place.unite(),
                    s != null ? s.chambre() : place == null ? null : place.chambre(),
                    s != null ? s.lit() : place == null ? null : place.lit(),
                    ipp, s == null ? null : s.patient().nomAffiche(), liaison != null && liaison.connecte(),
                    liaison == null ? null : liaison.depuis(), liaison == null ? null : liaison.derniereMesure(),
                    reception.sequences().deLAppareil(id).filter(l -> l.patientId() != null && l.patientId().equals(ipp))
                            .map(l -> l.perdues()).orElse(null)));
        }
        r.sort(Comparator.comparing(Moniteur::chambre, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Moniteur::appareilId));
        return r;
    }

    record Constat(EtatMoniteur etat, String detail) {}

    /**
     * L'état d'un moniteur. « Déconnecté » et « en panne » ne se confondent pas : dans le premier cas le poste n'a plus
     * de liaison avec l'appareil, dans le second la liaison est bonne mais des mesures manquent.
     */
    Constat etat(String ipp, Instant affecteDepuis, ServeurReception.EtatLiaison liaison, Set<TypeParametre> pertes,
                 boolean revoque, Instant maintenant) {
        if (revoque) return new Constat(EtatMoniteur.DECONNECTE, "Certificat révoqué");
        if (ipp == null) return new Constat(EtatMoniteur.DISPONIBLE, null);
        boolean enRoute = affecteDepuis != null && Duration.between(affecteDepuis, maintenant).compareTo(MISE_EN_ROUTE) < 0;
        if (liaison == null || !liaison.connecte()) {
            boolean dejaVu = liaison != null && (affecteDepuis == null || !liaison.depuis().isBefore(affecteDepuis));
            if (!dejaVu && enRoute) return new Constat(EtatMoniteur.ASSOCIE, "Première connexion attendue");
            return new Constat(EtatMoniteur.DECONNECTE, dejaVu ? "Plus de liaison avec le poste" : "Jamais relié depuis l'affectation");
        }
        Duration relie = Duration.between(liaison.depuis(), maintenant);
        if (liaison.derniereMesure() == null || liaison.derniereMesure().isBefore(liaison.depuis())) {
            // Un appareil figé est coupé puis se relie sans cesse : les pertes de signal le trahissent dès la reconnexion.
            return pertes.isEmpty() && relie.compareTo(SILENCE_MAX) < 0
                    ? new Constat(EtatMoniteur.ASSOCIE, "Première mesure attendue")
                    : new Constat(EtatMoniteur.EN_PANNE, "Relié, mais n'envoie aucune mesure");
        }
        // Juste après une reconnexion, une température (une par minute) n'a pas encore eu le temps de revenir.
        String manquants = pertes.stream().filter(t -> relie.compareTo(moteur.regles().delaiPerteSignal(t)) >= 0)
                .map(TypeParametre::libelle).collect(Collectors.joining(", "));
        return manquants.isEmpty() ? new Constat(EtatMoniteur.CONNECTE, null)
                : new Constat(EtatMoniteur.EN_PANNE, "Sans signal : " + manquants);
    }
}
