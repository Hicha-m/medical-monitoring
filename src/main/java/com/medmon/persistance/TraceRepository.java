package com.medmon.persistance;

import com.medmon.modele.Acquittement;
import com.medmon.modele.EntreeAudit;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Traçabilité : acquittements des alertes et journal d'audit des actions des soignants. */
public interface TraceRepository {
    /**
     * Enregistre l'acquittement d'une alerte active.
     *
     * @return false si l'alerte est inconnue, terminée ou déjà acquittée (le premier acquittement fait foi)
     */
    boolean acquitter(long alerteId, String par, Instant a);

    /** Acquittements des alertes encore actives (pour les écrans qui se connectent). */
    Map<Long, Acquittement> acquittementsActifs();

    void noter(EntreeAudit entree);

    /** Dernières entrées du journal d'audit, les plus récentes d'abord. */
    List<EntreeAudit> audit(int max);
}
