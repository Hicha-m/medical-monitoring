package com.medmon.persistance.memoire;

import com.medmon.modele.Acquittement;
import com.medmon.modele.Alerte;
import com.medmon.modele.EntreeAudit;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.TraceRepository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/** Traces en mémoire (persistance « memoire » et tests) ; garde les 10 000 dernières entrées d'audit. */
public final class MemoireTraces implements TraceRepository {
    private static final int MAX_AUDIT = 10_000;
    private final AlerteRepository alertes;
    private final Map<Long, Acquittement> acquittements = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<EntreeAudit> journal = new ConcurrentLinkedDeque<>();

    public MemoireTraces(AlerteRepository alertes) { this.alertes = alertes; }

    @Override
    public boolean acquitter(long alerteId, String par, Instant a) {
        boolean active = alertes.actives().stream().map(Alerte::id).anyMatch(id -> id != null && id == alerteId);
        return active && acquittements.putIfAbsent(alerteId, new Acquittement(alerteId, par, a)) == null;
    }

    @Override
    public Map<Long, Acquittement> acquittementsActifs() {
        Map<Long, Acquittement> r = new HashMap<>();
        for (Alerte al : alertes.actives()) {
            Acquittement ac = al.id() == null ? null : acquittements.get(al.id());
            if (ac != null) r.put(al.id(), ac);
        }
        return r;
    }

    @Override
    public void noter(EntreeAudit entree) {
        journal.addFirst(entree);
        while (journal.size() > MAX_AUDIT) journal.pollLast();
    }

    @Override
    public List<EntreeAudit> audit(int max) {
        List<EntreeAudit> r = new ArrayList<>();
        for (EntreeAudit e : journal) {
            if (r.size() >= max) break;
            r.add(e);
        }
        return r;
    }
}
