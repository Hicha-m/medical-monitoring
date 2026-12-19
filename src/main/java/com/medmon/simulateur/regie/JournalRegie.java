package com.medmon.simulateur.regie;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;

/**
 * Journal de tout ce que la régie a fait (qui, quand, sur quel patient, quoi), gardé en mémoire (les
 * {@value #CAPACITE} dernières entrées) et recopié dans le journal du simulateur. Sert à comparer, pendant un test,
 * l'instant où une anomalie a été injectée et l'instant où le poste de surveillance l'a montrée.
 * Verrou {@link ReentrantLock} et non {@code synchronized} : n'épingle pas les threads virtuels (voir D-03).
 */
public final class JournalRegie {
    private static final Logger JOURNAL = Logger.getLogger("com.medmon.simulateur.regie");
    static final int CAPACITE = 500;

    /** Une entrée. {@code numero} croît de 1 en 1 : le panneau ne redemande que les entrées après la dernière vue. */
    public record Entree(long numero, long instantMs, String qui, String cible, String texte) {}

    private final ArrayDeque<Entree> entrees = new ArrayDeque<>();
    private final ReentrantLock verrou = new ReentrantLock();
    private long numero;

    public void noter(String qui, String cible, String texte) {
        verrou.lock();
        try {
            entrees.addLast(new Entree(++numero, System.currentTimeMillis(), qui, cible, texte));
            if (entrees.size() > CAPACITE) entrees.removeFirst();
        } finally {
            verrou.unlock();
        }
        JOURNAL.info(() -> "[régie] " + qui + (cible == null ? "" : " → " + cible) + " : " + texte);
    }

    /** Entrées de numéro supérieur à {@code apres}, de la plus ancienne à la plus récente. */
    public List<Entree> depuis(long apres) {
        verrou.lock();
        try {
            List<Entree> r = new ArrayList<>();
            for (Entree e : entrees) if (e.numero() > apres) r.add(e);
            return r;
        } finally {
            verrou.unlock();
        }
    }
}
