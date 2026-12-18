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
                           Duration delaiPerteSignal,
                           Map<TypeParametre, Duration> confirmationParType,
                           Map<TypeParametre, Duration> perteSignalParType) {

    /** Mêmes délais pour tous les paramètres. */
    public ReglesAlerte(Duration delaiConfirmation, Duration delaiConfirmationCritique, Duration delaiRetour,
                        Map<TypeParametre, Double> hysteresis, Duration delaiPerteSignal) {
        this(delaiConfirmation, delaiConfirmationCritique, delaiRetour, hysteresis, delaiPerteSignal, Map.of(), Map.of());
    }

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
        confirmationParType = copieDurees(confirmationParType);
        perteSignalParType = copieDurees(perteSignalParType);
    }

    private static Map<TypeParametre, Duration> copieDurees(Map<TypeParametre, Duration> source) {
        EnumMap<TypeParametre, Duration> copie = new EnumMap<>(TypeParametre.class);
        copie.putAll(Objects.requireNonNull(source, "délais par type"));
        copie.values().forEach(d -> {
            if (d.isNegative()) throw new IllegalArgumentException("délai négatif : " + d);
        });
        return Collections.unmodifiableMap(copie);
    }

    /**
     * Délai de confirmation d'un avertissement pour ce paramètre. Un paramètre mesuré rarement (tension toutes les
     * 30 s, température toutes les minutes) a un délai propre : une mesure de brassard est déjà une moyenne, attendre
     * la suivante retarderait l'alerte d'un cycle entier.
     */
    public Duration delaiConfirmation(TypeParametre type) {
        return confirmationParType.getOrDefault(type, delaiConfirmation);
    }

    /** Délai de confirmation d'une alerte critique : jamais plus long que celui d'un avertissement. */
    public Duration delaiConfirmationCritique(TypeParametre type) {
        Duration d = delaiConfirmation(type);
        return d.compareTo(delaiConfirmationCritique) < 0 ? d : delaiConfirmationCritique;
    }

    /** Délai de perte de signal pour ce paramètre (dépend de sa fréquence de mesure ; 0 = désactivé). */
    public Duration delaiPerteSignal(TypeParametre type) {
        return perteSignalParType.getOrDefault(type, delaiPerteSignal);
    }

    /** Marge d'hystérésis du type (0 si non configurée). */
    public double marge(TypeParametre type) {
        return hysteresis.getOrDefault(type, 0.0);
    }

    public boolean perteSignalActivee() {
        return !delaiPerteSignal.isZero() || perteSignalParType.values().stream().anyMatch(d -> !d.isZero());
    }
}
