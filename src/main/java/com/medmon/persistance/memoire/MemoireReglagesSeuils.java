package com.medmon.persistance.memoire;

import com.medmon.modele.ReglageSeuil;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.ReglageSeuilRepository;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Réglages de seuils en mémoire (persistance « memoire » et tests). */
public final class MemoireReglagesSeuils implements ReglageSeuilRepository {
    private record Cle(String sejourId, TypeParametre type) {}

    private final Map<Cle, ReglageSeuil> parCle = new ConcurrentHashMap<>();

    @Override public List<ReglageSeuil> duSejour(String sejourId) {
        return parCle.values().stream().filter(r -> r.sejourId().equals(sejourId)).toList();
    }

    @Override public void enregistrer(ReglageSeuil r) { parCle.put(new Cle(r.sejourId(), r.type()), r); }

    @Override public boolean retirer(String sejourId, TypeParametre type) { return parCle.remove(new Cle(sejourId, type)) != null; }
}
