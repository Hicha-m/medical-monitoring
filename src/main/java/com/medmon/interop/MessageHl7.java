package com.medmon.interop;

import com.medmon.modele.Mesure;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Sejour;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Message HL7 v2.6 {@code ORU^R01} : les dernières constantes d'un patient, dans le format que la plupart des
 * logiciels hospitaliers en place savent lire. Un segment OBX par constante, avec la plage du patient et le drapeau
 * d'anormalité (N, H, L, HH, LL). Structure proche du profil IHE PCD-01, avec des codes LOINC au lieu de MDC.
 */
final class MessageHl7 {
    private static final DateTimeFormatter DATE_HEURE = DateTimeFormatter.ofPattern("yyyyMMddHHmmss.SSSZ");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private MessageHl7() {}

    static String oru(Sejour s, Map<TypeParametre, Seuil> seuils, List<Mesure> dernieres, Instant maintenant, ZoneId zone,
                      String numero) {
        var p = s.patient();
        List<Mesure> mesures = dernieres.stream().sorted(Comparator.comparing(Mesure::type)).toList();
        Instant derniere = mesures.stream().map(Mesure::horodatage).max(Comparator.naturalOrder()).orElse(maintenant);
        StringBuilder m = new StringBuilder();
        segment(m, "MSH|^~\\&", "MEDMON", echapper(s.unite()), "SIH", "", date(maintenant, zone), "", "ORU^R01^ORU_R01",
                numero, "P", "2.6", "", "", "NE", "NE", "", "UNICODE UTF-8");
        segment(m, "PID", "1", "", echapper(p.ipp()) + "^^^MEDMON^PI", "", echapper(p.nom()) + "^" + echapper(p.prenom()), "",
                p.dateNaissance().format(DATE), p.sexe());
        segment(m, "PV1", "1", "I", echapper(s.unite()) + "^" + echapper(s.chambre()) + "^" + echapper(s.lit()),
                "", "", "", "", "", "", "", "", "", "", "", "", "", "", "", echapper(s.id()));
        segment(m, "OBR", "1", "", numero + "^MEDMON", "8716-3^Vital signs^LN", "", "", date(derniere, zone));
        int n = 0;
        for (Mesure x : mesures) {
            CodesLoinc c = CodesLoinc.de(x.type());
            Seuil seuil = seuils.get(x.type());
            segment(m, "OBX", Integer.toString(++n), "NM", c.code + "^" + c.nom + "^LN", "", nombre(x.valeur()),
                    c.ucum + "^^UCUM", seuil == null ? "" : nombre(seuil.min()) + "-" + nombre(seuil.max()),
                    CodesLoinc.interpretation(seuil, x.valeur()), "", "", "F", "", "", date(x.horodatage(), zone),
                    "", "", "", echapper(x.appareilId()));
        }
        return m.toString();
    }

    /** HL7 v2 termine chaque segment par un retour chariot seul (0x0D). */
    private static void segment(StringBuilder m, String... champs) { m.append(String.join("|", champs)).append('\r'); }

    private static String date(Instant i, ZoneId zone) { return DATE_HEURE.format(i.atZone(zone)); }

    private static String nombre(double v) { return com.medmon.web.Json.nombre(Math.round(v * 10) / 10.0); }

    /** Un « | » ou un retour chariot dans un nom ne doit pas créer un faux champ ni un faux segment. */
    static String echapper(String s) {
        if (s == null) return "";
        StringBuilder r = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '|' -> r.append("\\F\\");
                case '^' -> r.append("\\S\\");
                case '&' -> r.append("\\T\\");
                case '~' -> r.append("\\R\\");
                case '\\' -> r.append("\\E\\");
                default -> r.append(c < 0x20 ? ' ' : c);
            }
        }
        return r.toString();
    }
}
