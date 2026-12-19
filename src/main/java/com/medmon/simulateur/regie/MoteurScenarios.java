package com.medmon.simulateur.regie;

import com.medmon.simulateur.AppareilSimule;
import com.medmon.simulateur.scenario.Action;
import com.medmon.simulateur.scenario.Scenario;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Joue les scénarios sur les patients choisis. Les étapes d'un même instant forment une seule tâche planifiée,
 * exécutée dans l'ordre des lignes ; plusieurs scénarios peuvent tourner en même temps (sur des patients
 * différents, ou superposés sur le même : la dernière consigne gagne).
 */
public final class MoteurScenarios implements AutoCloseable {
    /** Exécutions terminées gardées pour l'affichage. */
    static final int HISTORIQUE = 30;

    public enum Etat { EN_COURS, TERMINE, ARRETE }

    /** Un scénario en cours (ou terminé) sur des patients. */
    public static final class Execution {
        private final long id;
        private final Scenario scenario;
        private final List<AppareilSimule> cibles;
        private final String qui;
        private final long debutMs;
        private final int etapes;
        private final AtomicInteger faites = new AtomicInteger();
        private final List<ScheduledFuture<?>> taches = new java.util.concurrent.CopyOnWriteArrayList<>();
        private volatile Etat etat = Etat.EN_COURS;
        private volatile long finMs;

        Execution(long id, Scenario scenario, List<AppareilSimule> cibles, String qui, long debutMs) {
            this.id = id;
            this.scenario = scenario;
            this.cibles = List.copyOf(cibles);
            this.qui = qui;
            this.debutMs = debutMs;
            this.etapes = scenario.etapes().size();
        }

        public long id() { return id; }
        public Scenario scenario() { return scenario; }
        public List<AppareilSimule> cibles() { return cibles; }
        public String qui() { return qui; }
        public long debutMs() { return debutMs; }
        public long finMs() { return finMs; }
        public Etat etat() { return etat; }
        public int etapes() { return etapes; }
        public int etapesFaites() { return faites.get(); }
    }

    private final JournalRegie journal;
    private final ScheduledExecutorService ordonnanceur = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("regie-scenarios").daemon(true).factory());
    private final Map<Long, Execution> executions = new LinkedHashMap<>();
    private final ReentrantLock verrou = new ReentrantLock();
    private final AtomicLong prochainId = new AtomicLong();

    public MoteurScenarios(JournalRegie journal) {
        this.journal = journal;
    }

    /** Lance {@code scenario} sur {@code cibles} ; la première étape part tout de suite si elle est à 0. */
    public Execution lancer(Scenario scenario, List<AppareilSimule> cibles, String qui) {
        if (cibles.isEmpty()) throw new IllegalArgumentException("aucun patient choisi");
        Execution ex = new Execution(prochainId.incrementAndGet(), scenario, cibles, qui, System.currentTimeMillis());
        journal.noter(qui, noms(cibles), "lance « " + scenario.titre() + " »"
                + (scenario.dureeMs() > 0 ? " (" + duree(scenario.dureeMs()) + ")" : ""));
        TreeMap<Long, List<Scenario.Etape>> parInstant = new TreeMap<>();
        for (Scenario.Etape e : scenario.etapes()) parInstant.computeIfAbsent(e.instantMs(), k -> new ArrayList<>()).add(e);
        verrou.lock();
        try {
            executions.put(ex.id, ex);
            purger();
            for (var groupe : parInstant.entrySet()) {
                ex.taches.add(ordonnanceur.schedule(() -> jouer(ex, groupe.getValue()), groupe.getKey(), TimeUnit.MILLISECONDS));
            }
            // Fin : après la dernière étape et la fin de sa rampe (une consigne « en 25m » agit encore 25 min).
            ex.taches.add(ordonnanceur.schedule(() -> terminer(ex), scenario.dureeMs(), TimeUnit.MILLISECONDS));
        } finally {
            verrou.unlock();
        }
        return ex;
    }

    private void jouer(Execution ex, List<Scenario.Etape> etapes) {
        if (ex.etat != Etat.EN_COURS) return;
        for (Scenario.Etape e : etapes) {
            Action a = e.action();
            for (AppareilSimule cible : ex.cibles) {
                try {
                    a.appliquer(cible);
                } catch (RuntimeException err) {
                    journal.noter("régie", cible.patientId(), "échec de « " + a.decrire() + " » : " + err.getMessage());
                }
            }
            journal.noter(ex.qui, noms(ex.cibles), a.decrire());
            ex.faites.incrementAndGet();
        }
    }

    private void terminer(Execution ex) {
        if (ex.etat == Etat.EN_COURS) {
            ex.etat = Etat.TERMINE;
            ex.finMs = System.currentTimeMillis();
            if (ex.etapes > 1) journal.noter(ex.qui, noms(ex.cibles), "fin de « " + ex.scenario.titre() + " »");
        }
    }

    /**
     * Arrête une exécution (les étapes restantes ne seront pas jouées). Avec {@code normaliser}, ses patients
     * reviennent aussi à la normale (en {@code transitionMs}).
     */
    public boolean arreter(long id, boolean normaliser, long transitionMs, String qui) {
        Execution ex;
        verrou.lock();
        try {
            ex = executions.get(id);
        } finally {
            verrou.unlock();
        }
        if (ex == null || ex.etat != Etat.EN_COURS) {
            if (ex != null && normaliser) normaliser(ex.cibles, transitionMs, qui);
            return ex != null;
        }
        ex.etat = Etat.ARRETE;
        ex.finMs = System.currentTimeMillis();
        ex.taches.forEach(t -> t.cancel(false));
        journal.noter(qui, noms(ex.cibles), "arrête « " + ex.scenario.titre() + " »");
        if (normaliser) normaliser(ex.cibles, transitionMs, qui);
        return true;
    }

    /** Arrête tous les scénarios en cours ; renvoie le nombre arrêté. */
    public int arreterTout(String qui) {
        int n = 0;
        for (Execution ex : executions()) {
            if (ex.etat == Etat.EN_COURS && arreter(ex.id, false, 0, qui)) n++;
        }
        return n;
    }

    /** Remet des patients à la normale tout de suite (hors scénario). */
    public void normaliser(List<AppareilSimule> cibles, long transitionMs, String qui) {
        Action a = new Action.Reinitialiser(transitionMs);
        cibles.forEach(a::appliquer);
        journal.noter(qui, noms(cibles), a.decrire());
    }

    /** Exécutions en cours puis récentes, de la plus récente à la plus ancienne. */
    public List<Execution> executions() {
        verrou.lock();
        try {
            List<Execution> r = new ArrayList<>(executions.values());
            java.util.Collections.reverse(r);
            return r;
        } finally {
            verrou.unlock();
        }
    }

    /** Garde toutes les exécutions en cours et les {@value #HISTORIQUE} dernières terminées. */
    private void purger() {
        long terminees = executions.values().stream().filter(e -> e.etat != Etat.EN_COURS).count();
        var it = executions.values().iterator();
        while (terminees > HISTORIQUE && it.hasNext()) {
            if (it.next().etat != Etat.EN_COURS) {
                it.remove();
                terminees--;
            }
        }
    }

    static String noms(List<AppareilSimule> cibles) {
        if (cibles.size() > 4) return cibles.size() + " patients";
        return String.join(", ", cibles.stream().map(AppareilSimule::patientId).toList());
    }

    private static String duree(long ms) {
        long s = Math.round(ms / 1000.0);
        return s < 60 ? s + " s" : (s / 60) + " min" + (s % 60 > 0 ? " " + s % 60 + " s" : "");
    }

    @Override
    public void close() {
        ordonnanceur.shutdownNow();
    }
}
