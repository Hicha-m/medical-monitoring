package com.medmon.patients;

import java.time.Instant;
import java.util.Objects;

/**
 * Une étape du parcours d'un séjour : où était le patient, et quel moniteur le surveillait, à partir de {@code debut}
 * (jusqu'au mouvement suivant, ou jusqu'à la sortie).
 */
public record Mouvement(String sejourId, Instant debut, String unite, String chambre, String lit, String appareilId) {
    public Mouvement {
        Objects.requireNonNull(sejourId, "sejourId");
        Objects.requireNonNull(debut, "debut");
    }

    public static Mouvement de(Sejour s, Instant debut) {
        return new Mouvement(s.id(), debut, s.unite(), s.chambre(), s.lit() == null ? "A" : s.lit(), s.appareilId());
    }

    /** Même lit et même appareil : le patient n'a pas bougé. */
    public boolean memePlace(Mouvement autre) {
        return unite.equals(autre.unite) && chambre.equals(autre.chambre) && lit.equals(autre.lit)
                && Objects.equals(appareilId, autre.appareilId);
    }
}
