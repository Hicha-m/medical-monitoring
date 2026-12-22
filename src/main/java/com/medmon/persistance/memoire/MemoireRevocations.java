package com.medmon.persistance.memoire;

import com.medmon.modele.Revocation;
import com.medmon.persistance.RevocationRepository;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Révocations en mémoire (persistance « memoire » et tests). */
public final class MemoireRevocations implements RevocationRepository {
    private final Map<String, Revocation> parCle = new ConcurrentHashMap<>();

    @Override public List<Revocation> toutes() { return List.copyOf(parCle.values()); }

    @Override public void ajouter(Revocation r) { parCle.putIfAbsent(r.appareilId() + "|" + r.serie(), r); }

    @Override public boolean retirer(String appareilId, String serie) { return parCle.remove(appareilId + "|" + serie) != null; }
}
