package com.medmon.traitement;

import com.medmon.diffusion.DiffuseurEvenements;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;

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
        ReentrantLock verrou = verrous.computeIfAbsent(mesure.patientId() + "|" + mesure.type().name(),
                k -> new ReentrantLock());
        verrou.lock();
        try {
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
