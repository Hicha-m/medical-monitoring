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
        Duration delai = moteur.regles().delaiPerteSignal();
        if (delai.isZero()) return 0;
        int ouvertes = 0;
        for (Map.Entry<String, DernierSignal> e : derniersSignaux.entrySet()) {
            DernierSignal d = e.getValue();
            if (Duration.between(d.recueA(), maintenant).compareTo(delai) < 0) continue;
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
        try {
            if (fermee.id() == null) {
                LOG.warning("fermeture d'une alerte sans id (ouverture non enregistrée) : " + fermee);
            } else {
                alerteRepository.fermer(fermee);
            }
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "fermeture de l'alerte impossible en base : " + fermee, e);
        }
        publierAlerte(fermee);
    }

    private void traiterOuverture(Alerte ouverte) {
        Alerte aDiffuser = ouverte;
        try {
            Alerte enregistree = alerteRepository.ouvrir(ouverte);
            if (enregistree != null && enregistree.id() != null) {
                aDiffuser = moteur.enregistrerId(ouverte, enregistree.id());
            }
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "ouverture de l'alerte impossible en base : " + ouverte, e);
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
