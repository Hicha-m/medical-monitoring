package com.medmon.persistance;

import com.medmon.modele.AgregatMinute;
import com.medmon.modele.BilanParametre;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Sejour;

import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bilan de chaque séjour terminé, gardé à vie (ADR 0018). Calculé peu après la sortie à partir des résumés par
 * minute (ou par heure quand les minutes ont déjà été supprimées), en environ {@link #POINTS} points par paramètre.
 * Un séjour sans aucune mesure reçoit un bilan vide (une ligne témoin) pour ne pas être recalculé à chaque tour.
 */
public final class BilansSejours {
    /** Nombre de points visé par paramètre, quelle que soit la durée du séjour. */
    public static final int POINTS = 200;
    /** Pas possibles, en secondes : on prend le plus petit qui donne au plus {@link #POINTS} points. */
    static final int[] PAS = {60, 120, 300, 600, 900, 1800, 3600, 7200, 10800, 21600, 43200, 86400};
    /** Attente après la sortie : les dernières minutes doivent être résumées (Conservation.MARGE + un tour). */
    static final Duration ATTENTE = Duration.ofMinutes(4);
    private static final Duration DETAIL_MAX = Duration.ofHours(6);
    static final short VIDE = Short.MAX_VALUE;

    private final MesureRepository mesures;
    private final SejourRepository sejours;
    private final Clock horloge;
    private final AtomicLong calcules = new AtomicLong();

    public BilansSejours(MesureRepository mesures, SejourRepository sejours, Clock horloge) {
        this.mesures = Objects.requireNonNull(mesures, "mesures");
        this.sejours = Objects.requireNonNull(sejours, "sejours");
        this.horloge = Objects.requireNonNull(horloge, "horloge");
    }

    /** Calcule les bilans des séjours terminés qui n'en ont pas encore (50 au plus par tour). */
    public int executerUnTour() {
        int n = 0;
        for (String id : mesures.sejoursSansBilan(horloge.instant().minus(ATTENTE), 50)) {
            Sejour s = sejours.parId(id).orElse(null);
            if (s == null || s.sortie() == null) continue;
            mesures.enregistrerBilan(id, calculer(s));
            n++;
        }
        calcules.addAndGet(n);
        return n;
    }

    public long calcules() { return calcules.get(); }

    /** Bilan de chaque paramètre mesuré pendant le séjour. */
    public List<BilanParametre> calculer(Sejour s) { return calculer(s, s.sortie(), false); }

    /**
     * Bilan provisoire d'un patient encore présent, jusqu'à {@code maintenant}. Les dernières minutes ne sont pas encore
     * résumées : elles sont lues dans le détail, sans quoi un patient admis depuis peu n'aurait aucun bilan.
     */
    public List<BilanParametre> provisoire(Sejour s, Instant maintenant) { return calculer(s, maintenant, true); }

    private List<BilanParametre> calculer(Sejour s, Instant fin, boolean avecDetail) {
        Instant debut = BlocMesures.minute(s.admission());
        String ipp = s.patient().ipp();
        java.util.Map<TypeParametre, List<AgregatMinute>> parType = new java.util.EnumMap<>(TypeParametre.class);
        for (TypeParametre t : TypeParametre.values()) {
            List<AgregatMinute> minutes = mesures.tendance(ipp, t, debut, fin);
            // Minutes déjà supprimées (budget) : les heures complètent le début du séjour.
            Instant premiereMinute = minutes.isEmpty() ? fin : minutes.getFirst().minute();
            List<AgregatMinute> tout = new ArrayList<>();
            for (AgregatMinute h : mesures.tendanceHoraire(ipp, t, debut.minus(Duration.ofHours(1)), premiereMinute)) {
                if (h.minute().plus(Duration.ofHours(1)).isAfter(premiereMinute) && !minutes.isEmpty()) continue;
                tout.add(h);
            }
            tout.addAll(minutes);
            if (avecDetail) tout.addAll(resumer(ipp, t, minutes.isEmpty() ? debut : minutes.getLast().minute().plusSeconds(60), fin));
            parType.put(t, tout);
        }
        if (avecDetail) {
            // Moniteur branché bien après l'admission : commencer à la première mesure, pas par des jours vides.
            Instant premiere = parType.values().stream().filter(l -> !l.isEmpty()).map(l -> l.getFirst().minute())
                    .min(java.util.Comparator.naturalOrder()).orElse(debut);
            if (premiere.isAfter(debut)) debut = premiere;
        }
        int pas = pas(Duration.between(debut, fin));
        List<BilanParametre> l = new ArrayList<>();
        for (var e : parType.entrySet()) {
            BilanParametre b = regrouper(e.getKey(), debut, fin, pas, e.getValue());
            if (b != null) l.add(b);
        }
        return l;
    }

    /** Minutes pas encore résumées, au plus {@link #DETAIL_MAX} : au-delà, la conservation ne tourne pas. */
    private List<AgregatMinute> resumer(String ipp, TypeParametre t, Instant depuis, Instant fin) {
        Instant limite = fin.minus(DETAIL_MAX);
        java.util.Map<Instant, java.util.DoubleSummaryStatistics> parMinute = new java.util.TreeMap<>();
        for (var m : mesures.historique(ipp, t, depuis.isBefore(limite) ? limite : depuis, fin)) {
            parMinute.computeIfAbsent(BlocMesures.minute(m.horodatage()), k -> new java.util.DoubleSummaryStatistics()).accept(m.valeur());
        }
        List<AgregatMinute> l = new ArrayList<>();
        parMinute.forEach((minute, v) -> l.add(new AgregatMinute(ipp, t, minute, v.getMin(), v.getMax(), v.getAverage(), (int) v.getCount())));
        return l;
    }

    /** Plus petit pas « rond » qui donne au plus {@link #POINTS} points pour cette durée. */
    public static int pas(Duration duree) {
        long s = Math.max(60, duree.toSeconds());
        for (int p : PAS) if (s / p <= POINTS) return p;
        return PAS[PAS.length - 1];
    }

    static BilanParametre regrouper(TypeParametre t, Instant debut, Instant fin, int pas, List<AgregatMinute> agregats) {
        if (agregats.isEmpty()) return null;
        int n = (int) Math.max(1, (Duration.between(debut, fin).toSeconds() + pas - 1) / pas);
        double[] min = new double[n], max = new double[n], somme = new double[n];
        long[] nombre = new long[n];
        double tMin = Double.POSITIVE_INFINITY, tMax = Double.NEGATIVE_INFINITY, tSomme = 0;
        long tNombre = 0;
        for (AgregatMinute a : agregats) {
            int i = (int) Math.floorDiv(Duration.between(debut, a.minute()).toSeconds(), pas);
            if (i < 0) i = 0;
            if (i >= n) i = n - 1;
            if (nombre[i] == 0) { min[i] = a.minimum(); max[i] = a.maximum(); }
            min[i] = Math.min(min[i], a.minimum());
            max[i] = Math.max(max[i], a.maximum());
            somme[i] += a.moyenne() * a.nombre();
            nombre[i] += a.nombre();
            tMin = Math.min(tMin, a.minimum());
            tMax = Math.max(tMax, a.maximum());
            tSomme += a.moyenne() * a.nombre();
            tNombre += a.nombre();
        }
        if (tNombre == 0) return null;
        List<BilanParametre.Point> points = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            points.add(nombre[i] == 0 ? null : new BilanParametre.Point(dixieme(min[i]), dixieme(max[i]), dixieme(somme[i] / nombre[i])));
        }
        return new BilanParametre(t, debut, pas, dixieme(tMin), dixieme(tMax), dixieme(tSomme / tNombre), tNombre, points);
    }

    private static double dixieme(double v) { return BlocMesures.dixiemes(v) / 10.0; }

    /** Points d'un bilan : trois entiers de 16 bits par pas (min, max, moyenne en dixièmes), 6 octets. */
    public static byte[] encoderPoints(List<BilanParametre.Point> points) {
        ByteBuffer b = ByteBuffer.allocate(points.size() * 6);
        for (BilanParametre.Point p : points) {
            if (p == null) { b.putShort(VIDE).putShort(VIDE).putShort(VIDE); continue; }
            b.putShort(BlocMesures.dixiemes(p.minimum())).putShort(BlocMesures.dixiemes(p.maximum()))
                    .putShort(BlocMesures.dixiemes(p.moyenne()));
        }
        return b.array();
    }

    public static List<BilanParametre.Point> decoderPoints(byte[] octets) {
        ByteBuffer b = ByteBuffer.wrap(octets);
        List<BilanParametre.Point> l = new ArrayList<>(octets.length / 6);
        while (b.remaining() >= 6) {
            short mi = b.getShort(), ma = b.getShort(), mo = b.getShort();
            l.add(mi == VIDE && ma == VIDE ? null : new BilanParametre.Point(mi / 10.0, ma / 10.0, mo / 10.0));
        }
        return l;
    }
}
