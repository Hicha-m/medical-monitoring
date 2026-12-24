package com.medmon.web;

import com.medmon.modele.Onde;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Courbes ECG et pouls en direct (ADR 0035). Un écran ne reçoit que les courbes du patient dont le dossier est ouvert :
 * les envoyer toutes à tous les écrans multiplierait leur trafic sans que personne ne puisse les regarder.
 * <p>
 * Les dernières secondes de chaque patient restent en mémoire, pour que le tracé soit déjà rempli à l'ouverture.
 * Rien n'est écrit en base. Une courbe ne passe ni par les alertes ni par leur file : elle ne peut pas les retarder.
 * Thread-safe.
 */
public final class FluxOndes implements AutoCloseable {
    /** Un peu plus que la largeur du tracé (6 s). */
    static final Duration MEMOIRE = Duration.ofSeconds(8);
    /** Un patient sans courbe depuis ce délai est oublié (sortie, moniteur débranché). */
    static final Duration OUBLI = Duration.ofSeconds(60);
    /** Morceaux en attente par écran : au-delà, l'écran est trop lent, il est déconnecté et se reconnecte seul. */
    private static final int CAPACITE_FILE = 500;

    private static final class Patient {
        final ReentrantLock verrou = new ReentrantLock();
        final Deque<Onde> recentes = new ArrayDeque<>();
        final Set<DiffuseurSse.Client> ecrans = new HashSet<>();
        long derniereNanos = System.nanoTime();
        /** Retiré de la table : il faut en reprendre un autre. */
        boolean oublie;
    }

    private final Map<String, Patient> patients = new ConcurrentHashMap<>();
    /** Écrit vers chaque écran dans son propre thread, avec les mêmes règles que le flux principal. */
    private final DiffuseurSse diffuseur;
    private final AtomicLong recues = new AtomicLong();
    private final AtomicLong prochainMenage = new AtomicLong(System.nanoTime() + OUBLI.toNanos());

    public FluxOndes(long periodePingSecondes, int clientsMax) {
        diffuseur = new DiffuseurSse(CAPACITE_FILE, periodePingSecondes, clientsMax);
    }

    public void recevoir(Onde o) {
        recues.incrementAndGet();
        avec(o.patientId(), p -> {
            p.derniereNanos = System.nanoTime();
            // Horloge du moniteur reculée : l'ancien tracé n'est plus à sa place.
            if (!p.recentes.isEmpty() && o.debut().isBefore(p.recentes.getLast().debut())) p.recentes.clear();
            p.recentes.addLast(o);
            var limite = o.debut().minus(MEMOIRE);
            while (p.recentes.getFirst().debut().isBefore(limite)) p.recentes.removeFirst();
            if (p.ecrans.isEmpty()) return null;
            byte[] evenement = evenement(o);
            p.ecrans.removeIf(e -> {
                if (e.deposer(evenement)) return false;
                diffuseur.retirer(e);
                return true;
            });
            return null;
        });
        long prevu = prochainMenage.get(), maintenant = System.nanoTime();
        if (maintenant - prevu >= 0 && prochainMenage.compareAndSet(prevu, maintenant + OUBLI.toNanos())) menage(OUBLI);
    }

    /** Abonne un écran aux courbes d'un patient ; null s'il y a déjà trop d'écrans. */
    DiffuseurSse.Client inscrire(String patientId, OutputStream sortie) {
        DiffuseurSse.Client c = diffuseur.inscrire(sortie);
        if (c == null) return null;
        avec(patientId, p -> {
            // Sous le même verrou que recevoir : aucun morceau perdu ni envoyé deux fois entre la reprise et le direct.
            for (Onde o : p.recentes) c.deposer(evenement(o));
            return p.ecrans.add(c);
        });
        return c;
    }

    void retirer(String patientId, DiffuseurSse.Client c) {
        diffuseur.retirer(c);
        Patient p = patients.get(patientId);
        if (p == null) return;
        p.verrou.lock();
        try {
            p.ecrans.remove(c);
        } finally {
            p.verrou.unlock();
        }
    }

    private void avec(String patientId, java.util.function.Function<Patient, Object> action) {
        while (true) {
            Patient p = patients.computeIfAbsent(patientId, k -> new Patient());
            p.verrou.lock();
            try {
                if (p.oublie) continue;
                action.apply(p);
                return;
            } finally {
                p.verrou.unlock();
            }
        }
    }

    void menage(Duration age) {
        patients.forEach((id, p) -> {
            p.verrou.lock();
            try {
                if (!p.ecrans.isEmpty() || System.nanoTime() - p.derniereNanos < age.toNanos()) return;
                p.oublie = true;
                patients.remove(id, p);
            } finally {
                p.verrou.unlock();
            }
        });
    }

    private static byte[] evenement(Onde o) {
        return DiffuseurSse.evenement("onde", "{\"type\":" + Json.texte(o.type().name()) + ",\"debut\":" + o.debut().toEpochMilli()
                + ",\"pas\":" + o.pasMs() + ",\"v\":\"" + Base64.getEncoder().encodeToString(o.echantillons()) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Morceaux de courbe reçus depuis le démarrage. */
    public long recues() { return recues.get(); }

    /** Écrans qui regardent une courbe en ce moment. */
    public int ecrans() { return diffuseur.nombreClients(); }

    int patientsSuivis() { return patients.size(); }

    @Override
    public void close() { diffuseur.close(); }
}
