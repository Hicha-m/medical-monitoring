package com.medmon.traitement;

import com.medmon.modele.TypeParametre;

import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * Règles contre les fausses alertes (« fatigue d'alarme ») :
 * <ul>
 *   <li>{@code delaiConfirmation} : une valeur hors plage doit le rester ce temps avant qu'une alerte
 *       d'avertissement soit levée. Un pic passager (patient qui bouge, capteur déplacé) ne sonne pas ;</li>
 *   <li>{@code delaiConfirmationCritique} : idem pour une valeur critique, plus court pour ne pas retarder
 *       une vraie urgence ;</li>
 *   <li>{@code hysteresis} : marge par paramètre. Une alerte HAUTE ne se ferme que sous {@code max - marge},
 *       une alerte BASSE qu'au-dessus de {@code min + marge}. Une valeur qui oscille autour du seuil
 *       ne fait donc pas clignoter l'alerte ;</li>
 *   <li>{@code delaiRetour} : la valeur doit rester revenue dans la plage ce temps avant la fermeture ;</li>
 *   <li>{@code delaiPerteSignal} : sans mesure depuis ce délai, une alerte technique SIGNAL_PERDU est levée
 *       (0 = désactivé).</li>
 * </ul>
 */
public record ReglesAlerte(Duration delaiConfirmation, Duration delaiConfirmationCritique,
                           Duration delaiRetour, Map<TypeParametre, Double> hysteresis,
                           Duration delaiPerteSignal) {

    /** Aucun filtrage : alerte dès la première valeur hors plage, fermeture dès le retour (comportement du MVP). */
    public static final ReglesAlerte AUCUNE = new ReglesAlerte(Duration.ZERO, Duration.ZERO, Duration.ZERO,
            Map.of(), Duration.ZERO);

    public ReglesAlerte {
        Objects.requireNonNull(delaiConfirmation, "delaiConfirmation");
        Objects.requireNonNull(delaiConfirmationCritique, "delaiConfirmationCritique");
        Objects.requireNonNull(delaiRetour, "delaiRetour");
        Objects.requireNonNull(delaiPerteSignal, "delaiPerteSignal");
        for (Duration d : new Duration[]{delaiConfirmation, delaiConfirmationCritique, delaiRetour, delaiPerteSignal}) {
            if (d.isNegative()) throw new IllegalArgumentException("délai négatif : " + d);
        }
        EnumMap<TypeParametre, Double> copie = new EnumMap<>(TypeParametre.class);
        copie.putAll(Objects.requireNonNull(hysteresis, "hysteresis"));
        copie.values().forEach(m -> {
            if (m < 0) throw new IllegalArgumentException("marge d'hystérésis négative : " + m);
        });
        hysteresis = Collections.unmodifiableMap(copie);
    }

    /** Marge d'hystérésis du type (0 si non configurée). */
    public double marge(TypeParametre type) {
        return hysteresis.getOrDefault(type, 0.0);
    }

    public boolean perteSignalActivee() {
        return !delaiPerteSignal.isZero();
    }
}
