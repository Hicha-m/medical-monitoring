package com.medmon.persistance.memoire;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.FabriqueRepositories;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.PersistanceException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Persistance en mémoire, sans base : pour les démonstrations et pour mesurer le reste du programme
 * sans le coût du SGBD (bancs d'essai). Rien n'est conservé à l'arrêt. Garde au plus
 * {@code maxMesures} mesures (les plus anciennes sont oubliées) pour ne pas épuiser la mémoire.
 */
public final class MemoireFabrique implements FabriqueRepositories {
    private final Map<String, ConcurrentLinkedQueue<Mesure>> parPatientType = new ConcurrentHashMap<>();
    private final AtomicLong total = new AtomicLong();
    private final long maxMesures;
    private final Map<Long, Alerte> alertes = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    public MemoireFabrique() { this(2_000_000); }

    public MemoireFabrique(long maxMesures) { this.maxMesures = maxMesures; }

    private final MesureRepository mesures = new MesureRepository() {
        @Override
        public void enregistrer(Mesure m) {
            ConcurrentLinkedQueue<Mesure> file = parPatientType.computeIfAbsent(
                    m.patientId() + "|" + m.type().name(), k -> new ConcurrentLinkedQueue<>());
            file.add(m);
            if (total.incrementAndGet() > maxMesures && file.poll() != null) total.decrementAndGet();
        }

        @Override
        public List<Mesure> historique(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
            ConcurrentLinkedQueue<Mesure> file = parPatientType.get(patientId + "|" + type.name());
            if (file == null) return List.of();
            List<Mesure> r = new ArrayList<>();
            for (Mesure m : file) {
                if (!m.horodatage().isBefore(depuis) && !m.horodatage().isAfter(jusqua)) r.add(m);
            }
            r.sort(Comparator.comparing(Mesure::horodatage));
            return r;
        }
    };

    private final AlerteRepository repoAlertes = new AlerteRepository() {
        @Override
        public Alerte ouvrir(Alerte a) {
            if (a.id() != null) throw new IllegalArgumentException("alerte déjà enregistrée (id=" + a.id() + ")");
            Alerte avecId = a.avecId(sequence.incrementAndGet());
            alertes.put(avecId.id(), avecId);
            return avecId;
        }

        @Override
        public void fermer(Alerte a) {
            if (a.id() == null || alertes.replace(a.id(), a) == null) {
                throw new PersistanceException("alerte inconnue : id=" + a.id());
            }
        }

        @Override
        public void deplacer(String patientId, String chambre) {
            alertes.replaceAll((id, a) -> a.patientId().equals(patientId) && a.fin() == null ? a.dansChambre(chambre) : a);
        }

        @Override
        public List<Alerte> actives() {
            return alertes.values().stream().filter(a -> a.fin() == null)
                    .sorted(Comparator.comparing(Alerte::debut)).toList();
        }
    };

    private final MemoireTraces traces = new MemoireTraces(repoAlertes);

    private final Map<String, com.medmon.patients.Sejour> sejoursParId = new ConcurrentHashMap<>();

    private final com.medmon.persistance.SejourRepository sejours = new com.medmon.persistance.SejourRepository() {
        @Override
        public synchronized boolean enregistrer(com.medmon.patients.Sejour s) {
            var existant = sejoursParId.get(s.id());
            if (existant != null && !existant.enCours()) return false;
            sejoursParId.put(s.id(), s);
            return true;
        }

        private final Map<String, List<com.medmon.patients.Mouvement>> parcours = new ConcurrentHashMap<>();

        @Override
        public synchronized boolean noterMouvement(com.medmon.patients.Sejour s, Instant quand) {
            var connus = parcours.computeIfAbsent(s.id(), k -> new java.util.concurrent.CopyOnWriteArrayList<>());
            var m = com.medmon.patients.Mouvement.de(s, connus.isEmpty() ? s.admission() : quand);
            return (connus.isEmpty() || !connus.getLast().memePlace(m)) && connus.add(m);
        }

        @Override
        public List<com.medmon.patients.Mouvement> mouvements(String id) { return List.copyOf(parcours.getOrDefault(id, List.of())); }

        @Override
        public synchronized List<com.medmon.patients.Mouvement> dernieresPlacesDesAppareils() {
            Map<String, com.medmon.patients.Mouvement> r = new java.util.HashMap<>();
            for (var l : parcours.values()) {
                for (var m : l) if (m.appareilId() != null) r.merge(m.appareilId(), m, (a, b) -> b.debut().isBefore(a.debut()) ? a : b);
            }
            return List.copyOf(r.values());
        }

        @Override
        public synchronized boolean cloturer(String id, Instant sortie, com.medmon.patients.MotifSortie motif) {
            var s = sejoursParId.get(id);
            if (s == null || !s.enCours()) return false;
            sejoursParId.put(id, s.cloture(sortie, motif));
            return true;
        }

        @Override
        public List<com.medmon.patients.Sejour> enCours() {
            return sejoursParId.values().stream().filter(com.medmon.patients.Sejour::enCours)
                    .sorted(Comparator.comparing(com.medmon.patients.Sejour::chambre)).toList();
        }

        @Override
        public java.util.Optional<com.medmon.patients.Sejour> parId(String id) {
            return java.util.Optional.ofNullable(sejoursParId.get(id));
        }
    };

    @Override public void initialiserSchema() { }
    @Override public com.medmon.persistance.TraceRepository traces() { return traces; }
    @Override public MesureRepository mesures() { return mesures; }
    @Override public AlerteRepository alertes() { return repoAlertes; }
    @Override public com.medmon.persistance.SejourRepository sejours() { return sejours; }
    private final MemoireRevocations revocations = new MemoireRevocations();
    @Override public com.medmon.persistance.RevocationRepository revocations() { return revocations; }

    private final MemoireReglagesSeuils reglagesSeuils = new MemoireReglagesSeuils();
    @Override public com.medmon.persistance.ReglageSeuilRepository reglagesSeuils() { return reglagesSeuils; }
    @Override public void close() { }
}
