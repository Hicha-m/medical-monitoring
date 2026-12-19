package com.medmon.traitement;

import com.medmon.diffusion.DiffuseurEvenements;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Traitement de chaque mesure reçue, dans cet ordre :
 * <ol>
 *   <li>diffusion de la mesure au tableau de bord (prioritaire) ;</li>
 *   <li>évaluation des alertes : enregistrement en base puis diffusion
 *       (fermeture d'abord, puis ouverture) ;</li>
 *   <li>enregistrement de la mesure dans l'historique.</li>
 * </ol>
 * Une erreur de la base (ou de la diffusion) est journalisée et n'interrompt pas la suite.
 * Thread-safe : les étapes 2 sont sérialisées par couple (patient, type) pour que
 * l'id d'une alerte soit connu avant sa fermeture.
 *
 * <p>Perte de signal : le pipeline note l'heure de réception de la dernière mesure de chaque
 * (patient, type). {@link #verifierSignaux(Instant)}, appelée chaque seconde par le poste de surveillance,
 * lève une alerte SIGNAL_PERDU quand ce délai dépasse {@link ReglesAlerte#delaiPerteSignal()}.
 * L'alerte est enregistrée et diffusée comme les autres, même si aucun navigateur n'est ouvert,
 * et se ferme à la mesure suivante.</p>
 */
public final class PipelineTraitement implements ConsommateurMesures {
    private static final Logger LOG = Logger.getLogger(PipelineTraitement.class.getName());

    private final MoteurAlertes moteur;
    private final MesureRepository mesureRepository;
    private final AlerteRepository alerteRepository;
    private final DiffuseurEvenements diffuseur;
    // ReentrantLock et non synchronized : en Java 21, un thread virtuel qui attend (base, pool) dans un bloc
    // synchronized bloque aussi son thread porteur. Avec 1000 appareils, les quelques porteurs étaient
    // tous bloqués et le débit tombait à ~25 mesures/s (mesure D-02, docs/decisions.md).
    private final ConcurrentHashMap<String, ReentrantLock> verrous = new ConcurrentHashMap<>();

    /** Dernière mesure reçue par (patient, type), avec l'heure de réception du serveur. */
    private record DernierSignal(Mesure mesure, Instant recueA) {}

    private final ConcurrentHashMap<String, DernierSignal> derniersSignaux = new ConcurrentHashMap<>();

    /**
     * Dit si l'on attend des mesures de ce patient. Un patient sorti n'en envoie plus : son silence n'est pas une
     * perte de signal. Par défaut, tout le monde (un patient inconnu du SIH est surveillé comme les autres).
     */
    private volatile java.util.function.Predicate<String> signalAttendu = id -> true;

    public void definirSignalAttendu(java.util.function.Predicate<String> attendu) {
        this.signalAttendu = Objects.requireNonNull(attendu, "attendu");
    }

    /**
     * Alertes que la base n'a pas pu enregistrer (panne) : clé = l'alerte telle qu'ouverte (sans id),
     * valeur = sa version courante (fermée entre-temps si le paramètre est revenu dans la plage).
     * {@link #rattraperAlertes()} les réécrit dès que la base répond : aucune alerte n'est perdue.
     */
    private final ConcurrentHashMap<Alerte, Alerte> ouverturesEnAttente = new ConcurrentHashMap<>();
    /** Fermetures d'alertes (avec id) que la base n'a pas pu enregistrer. */
    private final java.util.concurrent.ConcurrentLinkedQueue<Alerte> fermeturesEnAttente = new java.util.concurrent.ConcurrentLinkedQueue<>();

    public PipelineTraitement(MoteurAlertes moteur, MesureRepository mesureRepository,
                              AlerteRepository alerteRepository, DiffuseurEvenements diffuseur) {
        this.moteur = Objects.requireNonNull(moteur, "moteur");
        this.mesureRepository = Objects.requireNonNull(mesureRepository, "mesureRepository");
        this.alerteRepository = Objects.requireNonNull(alerteRepository, "alerteRepository");
        this.diffuseur = Objects.requireNonNull(diffuseur, "diffuseur");
    }

    @Override
    public void consommer(Mesure mesure) {
        // 1) Le tableau de bord d'abord.
        try {
            diffuseur.publierMesure(mesure);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "diffusion de la mesure impossible : " + mesure, e);
        }

        // 2) Alertes.
        String cle = cle(mesure);
        derniersSignaux.put(cle, new DernierSignal(mesure, Instant.now()));
        ReentrantLock verrou = verrou(cle);
        verrou.lock();
        try {
            moteur.signalRetabli(mesure.patientId(), mesure.type(), mesure.horodatage())
                    .ifPresent(this::traiterFermeture);
            ResultatEvaluation resultat = moteur.evaluer(mesure);
            resultat.alerteFermee().ifPresent(this::traiterFermeture);
            resultat.alerteOuverte().ifPresent(this::traiterOuverture);
        } finally {
            verrou.unlock();
        }

        // 3) Historique.
        try {
            mesureRepository.enregistrer(mesure);
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "enregistrement de la mesure impossible : " + mesure, e);
        }
    }

    /**
     * Lève une alerte SIGNAL_PERDU pour chaque (patient, type) sans mesure depuis le délai configuré.
     * Sans effet si la perte de signal est désactivée (délai 0).
     *
     * @param maintenant heure courante du serveur
     * @return nombre d'alertes ouvertes par cet appel
     */
    public int verifierSignaux(Instant maintenant) {
        if (!moteur.regles().perteSignalActivee()) return 0;
        int ouvertes = 0;
        for (Map.Entry<String, DernierSignal> e : derniersSignaux.entrySet()) {
            DernierSignal d = e.getValue();
            Duration delai = moteur.regles().delaiPerteSignal(d.mesure().type());   // selon la fréquence du paramètre
            if (delai.isZero()) continue;
            if (Duration.between(d.recueA(), maintenant).compareTo(delai) < 0) continue;
            if (!signalAttendu.test(d.mesure().patientId())) {
                derniersSignaux.remove(e.getKey(), d);   // patient sorti : on cesse de l'attendre
                continue;
            }
            ReentrantLock verrou = verrou(e.getKey());
            verrou.lock();
            try {
                // Une mesure a pu arriver entre-temps : on relit sous le verrou.
                if (derniersSignaux.get(e.getKey()) != d) continue;
                Mesure m = d.mesure();
                var ouverte = moteur.signalPerdu(m.patientId(), m.chambre(), m.type(), m.horodatage(), m.valeur());
                if (ouverte.isPresent()) {
                    traiterOuverture(ouverte.get());
                    ouvertes++;
                }
            } finally {
                verrou.unlock();
            }
        }
        return ouvertes;
    }

    private static String cle(Mesure m) {
        return m.patientId() + "|" + m.type().name();
    }

    private ReentrantLock verrou(String cle) {
        return verrous.computeIfAbsent(cle, k -> new ReentrantLock());
    }

    private void traiterFermeture(Alerte fermee) {
        if (fermee.id() == null) {
            // Ouverture pas encore enregistrée (base en panne) : la fermeture sera écrite avec elle.
            Alerte ouverte = fermee.fermee(null);
            if (ouverturesEnAttente.computeIfPresent(ouverte, (k, v) -> fermee) == null) {
                LOG.warning("fermeture d'une alerte inconnue de la base : " + fermee);
            }
        } else {
            try {
                alerteRepository.fermer(fermee);
            } catch (RuntimeException e) {
                LOG.log(Level.SEVERE, "fermeture de l'alerte impossible en base, nouvel essai chaque seconde : " + fermee, e);
                fermeturesEnAttente.add(fermee);
            }
        }
        publierAlerte(fermee);
    }

    /**
     * Réécrit en base les alertes (ouvertures et fermetures) qu'une panne avait empêché d'enregistrer.
     * Appelée chaque seconde par le poste de surveillance ; s'arrête au premier échec (base encore en panne).
     *
     * @return nombre d'écritures rattrapées
     */
    public int rattraperAlertes() {
        int rattrapees = 0;
        for (Alerte ouverte : ouverturesEnAttente.keySet()) {
            ReentrantLock verrou = verrou(ouverte.patientId() + "|" + ouverte.type().name());
            verrou.lock();
            try {
                Alerte courante = ouverturesEnAttente.get(ouverte);
                if (courante == null) continue;
                Alerte enregistree = alerteRepository.ouvrir(ouverte);
                long id = enregistree.id();
                ouverturesEnAttente.remove(ouverte);
                rattrapees++;
                if (courante.estActive()) {
                    publierAlerte(moteur.enregistrerId(ouverte, id));
                } else {
                    Alerte fermee = courante.avecId(id);
                    publierAlerte(fermee);
                    alerteRepository.fermer(fermee);
                }
                LOG.info("alerte rattrapée en base après une panne : " + courante.avecId(id));
            } catch (RuntimeException e) {
                return rattrapees;   // base toujours indisponible : on réessaiera
            } finally {
                verrou.unlock();
            }
        }
        Alerte f;
        while ((f = fermeturesEnAttente.peek()) != null) {
            try {
                alerteRepository.fermer(f);
            } catch (RuntimeException e) {
                return rattrapees;
            }
            fermeturesEnAttente.poll();
            rattrapees++;
        }
        return rattrapees;
    }

    /**
     * Dernière mesure reçue de chaque (patient, paramètre), en mémoire : un écran qui s'ouvre affiche tout de suite
     * la tension ou la température, sans attendre leur prochaine mesure (30 s, 1 min) ni interroger la base.
     */
    public java.util.List<Mesure> dernieresMesures() {
        return derniersSignaux.values().stream().map(DernierSignal::mesure).toList();
    }

    /**
     * Le patient est sorti (fin de séjour) : ses alertes en cours sont fermées à l'instant de la sortie, on n'attend
     * plus ses mesures (pas de SIGNAL_PERDU quand l'appareil est débranché) et ses dernières valeurs disparaissent
     * de l'écran. Si des mesures arrivent encore (appareil resté branché), elles sont traitées normalement :
     * l'administratif ne fait jamais taire une alarme physiologique.
     *
     * @return nombre d'alertes fermées
     */
    public int oublierPatient(String patientId, Instant sortie) {
        int fermees = 0;
        for (var t : com.medmon.modele.TypeParametre.values()) {
            String cle = patientId + "|" + t.name();
            ReentrantLock verrou = verrou(cle);
            verrou.lock();
            try {
                derniersSignaux.remove(cle);
            } finally {
                verrou.unlock();
            }
        }
        java.util.List<Alerte> alertes;
        // Toutes les clés du patient, dans un ordre fixe : pas d'interblocage avec consommer().
        java.util.List<ReentrantLock> verrous = new java.util.ArrayList<>();
        for (var t : com.medmon.modele.TypeParametre.values()) verrous.add(verrou(patientId + "|" + t.name()));
        verrous.forEach(ReentrantLock::lock);
        try {
            alertes = moteur.oublierPatient(patientId, sortie);
            for (Alerte a : alertes) {
                traiterFermeture(a);
                fermees++;
            }
        } finally {
            verrous.forEach(ReentrantLock::unlock);
        }
        return fermees;
    }

    /** Écritures d'alertes en attente parce que la base ne répondait pas. */
    public int alertesEnAttenteBase() {
        return ouverturesEnAttente.size() + fermeturesEnAttente.size();
    }

    private void traiterOuverture(Alerte ouverte) {
        Alerte aDiffuser = ouverte;
        try {
            Alerte enregistree = alerteRepository.ouvrir(ouverte);
            if (enregistree != null && enregistree.id() != null) {
                aDiffuser = moteur.enregistrerId(ouverte, enregistree.id());
            }
        } catch (RuntimeException e) {
            // L'alerte est quand même suivie par le moteur et diffusée tout de suite (l'écran passe avant la base).
            LOG.log(Level.SEVERE, "ouverture de l'alerte impossible en base, nouvel essai chaque seconde : " + ouverte, e);
            ouverturesEnAttente.put(ouverte, ouverte);
        }
        publierAlerte(aDiffuser);
    }

    private void publierAlerte(Alerte alerte) {
        try {
            diffuseur.publierAlerte(alerte);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "diffusion de l'alerte impossible : " + alerte, e);
        }
    }
}
