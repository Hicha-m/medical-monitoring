package com.medmon.persistance;

import com.medmon.modele.ReglageSeuil;
import com.medmon.modele.TypeParametre;

import java.util.List;

/**
 * Seuils réglés à la main, par séjour et par paramètre (ADR 0025), gardés en base pour survivre à un redémarrage.
 * Ceux du service (ADR 0027) sont rangés sous {@link ReglageSeuil#SERVICE}.
 */
public interface ReglageSeuilRepository {
    List<ReglageSeuil> duSejour(String sejourId);

    /** Enregistre le réglage ; remplace celui du même séjour et du même paramètre. */
    void enregistrer(ReglageSeuil r);

    /** @return false si ce paramètre n'était pas réglé à la main */
    boolean retirer(String sejourId, TypeParametre type);
}
