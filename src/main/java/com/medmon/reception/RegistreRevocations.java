package com.medmon.reception;

import com.medmon.modele.Revocation;
import com.medmon.persistance.PersistanceException;
import com.medmon.persistance.RevocationRepository;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Certificats révoqués, modifiables pendant que le poste tourne (ADR 0020). La liste est lue en base au démarrage puis
 * gardée en mémoire : la vérification d'une connexion ne coûte pas de requête et marche même si la base est en panne.
 * Une révocation prévient la réception, qui coupe tout de suite les connexions ouvertes avec ce certificat.
 * Thread-safe.
 */
public final class RegistreRevocations {
    private final RevocationRepository depot;
    private final Map<String, Revocation> actives = new ConcurrentHashMap<>();
    private volatile Consumer<Revocation> auRetrait = r -> { };

    public RegistreRevocations(RevocationRepository depot) {
        this.depot = Objects.requireNonNull(depot, "depot");
        for (Revocation r : depot.toutes()) actives.put(cle(r.appareilId(), r.serie()), r);
    }

    /** Appelé à chaque nouvelle révocation (couper les connexions ouvertes). */
    void aChaqueRevocation(Consumer<Revocation> action) { this.auRetrait = Objects.requireNonNull(action); }

    public boolean estRevoque(String appareilId, String serie) {
        if (appareilId == null || actives.isEmpty()) return false;
        return actives.containsKey(cle(appareilId, Revocation.TOUS))
                || serie != null && actives.containsKey(cle(appareilId, serie));
    }

    /**
     * Révoque tout de suite, puis enregistre. L'ordre compte : même si la base est en panne, l'appareil volé est coupé.
     *
     * @return false si ce certificat était déjà révoqué
     * @throws PersistanceException si la révocation est active mais n'a pas pu être enregistrée
     */
    public boolean revoquer(Revocation r) {
        if (actives.putIfAbsent(cle(r.appareilId(), r.serie()), r) != null) return false;
        auRetrait.accept(r);
        depot.ajouter(r);
        return true;
    }

    /** Annule une révocation (appareil retrouvé) : en base d'abord, pour qu'elle ne revienne pas au redémarrage. */
    public boolean retablir(String appareilId, String serie) {
        boolean enBase = depot.retirer(appareilId, serie);
        return actives.remove(cle(appareilId, serie)) != null || enBase;
    }

    /** Révocations actives, les plus récentes d'abord. */
    public List<Revocation> liste() {
        return actives.values().stream().sorted(java.util.Comparator.comparing(Revocation::le).reversed()).toList();
    }

    private static String cle(String appareilId, String serie) { return appareilId + "|" + serie; }
}
