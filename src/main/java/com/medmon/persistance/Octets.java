package com.medmon.persistance;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Tailles lisibles par un humain dans la configuration : « 1Go », « 512 Mo », « 1.5 Go », « 2048 ». */
public final class Octets {
    private static final Pattern FORMAT = Pattern.compile("\\s*(\\d+(?:[.,]\\d+)?)\\s*([kKmMgGtT]?)([oObB]?)\\s*");

    private Octets() {}

    /** Octets correspondant au texte (unités ko, Mo, Go, To en puissances de 1024 ; sans unité : octets). */
    public static long lire(String texte) {
        Matcher m = FORMAT.matcher(texte == null ? "" : texte);
        if (!m.matches()) throw new IllegalArgumentException("taille illisible : « " + texte + " » (ex. 1Go, 512Mo)");
        double n = Double.parseDouble(m.group(1).replace(',', '.'));
        int puissance = switch (m.group(2).toLowerCase(Locale.ROOT)) {
            case "k" -> 1;
            case "m" -> 2;
            case "g" -> 3;
            case "t" -> 4;
            default -> 0;
        };
        return (long) (n * Math.pow(1024, puissance));
    }

    /** « 1,5 Go », « 820 Mo », « 12 ko ». */
    public static String lisible(long octets) {
        String[] unites = {"o", "ko", "Mo", "Go", "To"};
        double v = octets;
        int i = 0;
        while (Math.abs(v) >= 1024 && i < unites.length - 1) {
            v /= 1024;
            i++;
        }
        return (i == 0 ? String.valueOf(octets) : String.format(Locale.FRANCE, v < 10 ? "%.1f" : "%.0f", v)) + " " + unites[i];
    }
}
