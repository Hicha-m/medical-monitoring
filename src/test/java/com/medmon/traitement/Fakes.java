package com.medmon.traitement;

import com.medmon.diffusion.DiffuseurEvenements;
import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Fausses implémentations en mémoire pour les tests, avec un journal d'événements commun. */
final class Fakes {
    private Fakes() {}

    /** Journal ordonné des appels, partagé entre les faux (pour vérifier l'ordre). */
    static final class Journal {
        final List<String> evenements = Collections.synchronizedList(new ArrayList<>());

        void noter(String e) { evenements.add(e); }
    }

    static final class FauxDiffuseur implements DiffuseurEvenements {
        final Journal journal;
        final List<Mesure> mesures = Collections.synchronizedList(new ArrayList<>());
        final List<Alerte> alertes = Collections.synchronizedList(new ArrayList<>());

        FauxDiffuseur(Journal journal) { this.journal = journal; }

        @Override public void publierMesure(Mesure mesure) {
            mesures.add(mesure);
            journal.noter("diffusion-mesure " + mesure.valeur());
        }

        @Override public void publierAlerte(Alerte alerte) {
            alertes.add(alerte);
            journal.noter("diffusion-alerte " + alerte.niveau() + (alerte.estActive() ? " ouverte" : " fermee"));
        }
    }

    static final class FauxMesureRepository implements MesureRepository {
        final Journal journal;
        final List<Mesure> mesures = Collections.synchronizedList(new ArrayList<>());
        volatile boolean enPanne;

        FauxMesureRepository(Journal journal) { this.journal = journal; }

        @Override public void enregistrer(Mesure mesure) {
            journal.noter("enregistrement-mesure " + mesure.valeur());
            if (enPanne) throw new IllegalStateException("base indisponible");
            mesures.add(mesure);
        }

        @Override public List<Mesure> historique(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
            synchronized (mesures) {
                return mesures.stream()
                        .filter(m -> m.patientId().equals(patientId) && m.type() == type)
                        .filter(m -> !m.horodatage().isBefore(depuis) && !m.horodatage().isAfter(jusqua))
                        .toList();
            }
        }
    }

    static final class FauxAlerteRepository implements AlerteRepository {
        final Journal journal;
        final AtomicLong sequence = new AtomicLong();
        final List<Alerte> ouvertes = Collections.synchronizedList(new ArrayList<>());
        final List<Alerte> fermees = Collections.synchronizedList(new ArrayList<>());
        volatile boolean enPanne;

        FauxAlerteRepository(Journal journal) { this.journal = journal; }

        @Override public Alerte ouvrir(Alerte alerte) {
            journal.noter("base-ouvrir " + alerte.niveau());
            if (enPanne) throw new IllegalStateException("base indisponible");
            Alerte avecId = alerte.avecId(sequence.incrementAndGet());
            ouvertes.add(avecId);
            return avecId;
        }

        @Override public void fermer(Alerte alerte) {
            journal.noter("base-fermer " + alerte.niveau());
            if (enPanne) throw new IllegalStateException("base indisponible");
            if (alerte.id() == null || alerte.fin() == null) throw new IllegalArgumentException("alerte invalide");
            fermees.add(alerte);
        }

        @Override public List<Alerte> actives() {
            synchronized (ouvertes) {
                List<Long> idsFermes = fermees.stream().map(Alerte::id).toList();
                return ouvertes.stream().filter(a -> !idsFermes.contains(a.id())).toList();
            }
        }
    }
}
