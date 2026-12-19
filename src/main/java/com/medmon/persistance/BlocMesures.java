package com.medmon.persistance;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Les mesures d'une minute, pour un patient et un paramètre, rangées dans une seule ligne (ADR 0018) : une ligne
 * par mesure coûtait 52 octets (heure, valeur, type, patient, en-tête de ligne) ; ici chaque mesure tient en
 * <b>4 octets</b> : son décalage depuis le début de la minute en dixièmes de seconde (0 à 599) et sa valeur en
 * dixièmes (−3276,8 à 3276,7), deux entiers de 16 bits. L'heure et le patient ne sont écrits qu'une fois par ligne.
 * <p>
 * Pertes : l'heure est arrondie au dixième de seconde, la valeur au dixième (FC 72,0 ; T° 37,2 ; SpO2 97,4).
 * Aucune contrainte sur le rythme des mesures : un appareil peut en sauter, en doubler ou changer de fréquence.
 */
public final class BlocMesures {
    /** Octets par mesure dans un bloc. */
    public static final int OCTETS_PAR_MESURE = 4;
    static final int DIXIEMES_PAR_MINUTE = 600;

    private BlocMesures() {}

    /** Une valeur d'un bloc : instant et valeur, au dixième près. */
    public record Point(Instant instant, double valeur) {}

    public static Instant minute(Instant t) { return t.truncatedTo(ChronoUnit.MINUTES); }

    /** Valeur ramenée à ce qu'un bloc peut garder (dixième près, bornée). */
    public static short dixiemes(double valeur) {
        long d = Math.round(valeur * 10);
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, d));
    }

    /**
     * Encode des mesures d'une même minute (début {@code debut}), dans l'ordre reçu. Une mesure hors de la minute
     * est bornée à son début ou à sa fin (ne se produit pas : l'appelant groupe par minute).
     */
    public static byte[] encoder(Instant debut, List<? extends Point> points) {
        ByteBuffer b = ByteBuffer.allocate(points.size() * OCTETS_PAR_MESURE);
        for (Point p : points) {
            long ms = Duration.between(debut, p.instant()).toMillis();
            int dixieme = (int) Math.max(0, Math.min(DIXIEMES_PAR_MINUTE - 1, Math.round(ms / 100.0)));
            b.putShort((short) dixieme);
            b.putShort(dixiemes(p.valeur()));
        }
        return b.array();
    }

    public static List<Point> decoder(Instant debut, byte[] octets) {
        if (octets.length % OCTETS_PAR_MESURE != 0) throw new PersistanceException("bloc de mesures tronqué");
        ByteBuffer b = ByteBuffer.wrap(octets);
        List<Point> l = new ArrayList<>(octets.length / OCTETS_PAR_MESURE);
        while (b.hasRemaining()) {
            int dixieme = b.getShort() & 0xFFFF;
            double valeur = b.getShort() / 10.0;
            l.add(new Point(debut.plusMillis(dixieme * 100L), valeur));
        }
        return l;
    }

    /** Points d'un bloc remis sous forme de mesures (appareil et chambre inconnus : ils sont dans le séjour). */
    public static List<Mesure> mesures(String patientId, TypeParametre type, Instant debut, byte[] octets) {
        List<Mesure> l = new ArrayList<>();
        for (Point p : decoder(debut, octets)) l.add(new Mesure("", patientId, "", type, p.valeur(), p.instant()));
        return l;
    }
}
