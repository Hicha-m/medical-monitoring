package com.medmon.patients;

import com.medmon.protocole.CodecMessage;
import com.medmon.protocole.FormatInvalideException;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Messages du système d'information de l'hôpital (SIH) vers le poste de surveillance, sur la même connexion TLS que
 * les mesures (port de réception), comme les messages ADT (admission, sortie, transfert) de la norme HL7 :
 * <pre>
 * ADMISSION|v1|sejour=S…;ipp=4…;nom=Dupont;prenom=Jeanne;…      admission, ou mise à jour (appareil remplacé)
 * SORTIE|v1|sejour=S…;motif=RETOUR_DOMICILE;date=1766080000000   fin de séjour
 * RECENSEMENT|v1|etape=debut;unite=USC                           liste complète des séjours en cours, encadrée
 * RECENSEMENT|v1|etape=fin;unite=USC                             (après une reconnexion du SIH)
 * </pre>
 * Champs « clé=valeur » séparés par « ; ». Dans une valeur, seuls « % ; = | » et les caractères de contrôle sont
 * encodés (%XX) : les accents passent tels quels, une admission complète tient sous la limite de 1024 caractères
 * d'une ligne. Chaque champ est vérifié au décodage (longueur, caractères permis) : une identité ne peut pas
 * transporter de balise HTML ni de saut de ligne vers l'écran ou les journaux.
 */
public final class CodecAdmission {
    public static final String VERSION = "v1";

    /** Texte libre d'un dossier : lettres (accents compris), chiffres, espace et ponctuation courante, 160 au plus. */
    static final Pattern TEXTE = Pattern.compile("[\\p{L}\\p{M}0-9 ,.'’()/+°:&-]{0,160}");

    /** Un message du SIH décodé. */
    public sealed interface Message permits Admission, Sortie, Recensement {}

    /** Admission, ou mise à jour d'un séjour en cours (même numéro de séjour). */
    public record Admission(Sejour sejour) implements Message {}

    public record Sortie(String sejourId, MotifSortie motif, Instant date) implements Message {}

    /** Début ou fin d'un recensement complet des séjours en cours de l'unité. */
    public record Recensement(boolean debut, String unite) implements Message {}

    private CodecAdmission() {}

    /** Vrai si la ligne est un message du SIH (et non une mesure). */
    public static boolean estMessageSih(String ligne) {
        return ligne.startsWith("ADMISSION|") || ligne.startsWith("SORTIE|") || ligne.startsWith("RECENSEMENT|");
    }

    // ------------------------------------------------------------------ encodage

    public static String admission(Sejour s) {
        Patient p = s.patient();
        Map<String, String> c = new LinkedHashMap<>();
        c.put("sejour", s.id());
        c.put("unite", s.unite());
        c.put("chambre", s.chambre());
        c.put("lit", s.lit());
        c.put("appareil", s.appareilId());
        c.put("pathologie", s.pathologie());
        c.put("motif", s.motif());
        c.put("medecin", s.medecin());
        c.put("entree", s.modeEntree());
        c.put("admission", Long.toString(s.admission().toEpochMilli()));
        c.put("sortiePrevue", s.sortiePrevue() == null ? null : Long.toString(s.sortiePrevue().toEpochMilli()));
        c.put("ipp", p.ipp());
        c.put("nom", p.nom());
        c.put("prenom", p.prenom());
        c.put("sexe", p.sexe());
        c.put("naissance", p.dateNaissance().toString());
        c.put("nir", p.nir());
        c.put("groupe", p.groupeSanguin());
        c.put("taille", Integer.toString(p.tailleCm()));
        c.put("poids", String.format(Locale.ROOT, "%.1f", p.poidsKg()));
        c.put("tel", p.telephone());
        c.put("adresse", p.adresse());
        c.put("cp", p.codePostal());
        c.put("ville", p.ville());
        c.put("allergies", p.allergies());
        c.put("atcd", p.antecedents());
        c.put("traitement", p.traitement());
        c.put("medecinTraitant", p.medecinTraitant());
        c.put("prevenir", p.personnePrevenir());
        c.put("lien", p.lienPrevenir());
        c.put("telPrevenir", p.telephonePrevenir());
        return "ADMISSION|" + VERSION + "|" + champs(c);
    }

    public static String sortie(String sejourId, MotifSortie motif, Instant date) {
        Map<String, String> c = new LinkedHashMap<>();
        c.put("sejour", sejourId);
        c.put("motif", motif.name());
        c.put("date", Long.toString(date.toEpochMilli()));
        return "SORTIE|" + VERSION + "|" + champs(c);
    }

    public static String recensement(boolean debut, String unite) {
        return "RECENSEMENT|" + VERSION + "|etape=" + (debut ? "debut" : "fin") + ";unite=" + echapper(unite);
    }

    private static String champs(Map<String, String> c) {
        StringBuilder sb = new StringBuilder();
        c.forEach((k, v) -> {
            if (v == null) return;
            if (!sb.isEmpty()) sb.append(';');
            sb.append(k).append('=').append(echapper(v));
        });
        return sb.toString();
    }

    static String echapper(String v) {
        StringBuilder sb = new StringBuilder(v.length());
        for (char ch : v.toCharArray()) {
            if (ch == '%' || ch == ';' || ch == '=' || ch == '|' || ch < 0x20 || ch == 0x7f) {
                sb.append('%').append(String.format(Locale.ROOT, "%02X", (int) ch));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    static String desechapper(String v) throws FormatInvalideException {
        StringBuilder sb = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char ch = v.charAt(i);
            if (ch != '%') {
                sb.append(ch);
                continue;
            }
            if (i + 2 >= v.length()) throw new FormatInvalideException("échappement tronqué");
            try {
                sb.append((char) Integer.parseInt(v.substring(i + 1, i + 3), 16));
            } catch (NumberFormatException e) {
                throw new FormatInvalideException("échappement invalide");
            }
            i += 2;
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ décodage

    public static Message decoder(String ligne) throws FormatInvalideException {
        String[] p = ligne.strip().split("\\|", -1);
        if (p.length != 3) throw new FormatInvalideException("3 champs attendus, " + p.length + " reçus");
        if (!VERSION.equals(p[1])) throw new FormatInvalideException("version non supportée : " + p[1]);
        Map<String, String> c = new LinkedHashMap<>();
        for (String kv : p[2].split(";", -1)) {
            int i = kv.indexOf('=');
            if (i <= 0) throw new FormatInvalideException("champ sans « = »");
            if (c.put(kv.substring(0, i), desechapper(kv.substring(i + 1))) != null) {
                throw new FormatInvalideException("champ en double : " + kv.substring(0, i));
            }
        }
        return switch (p[0]) {
            case "ADMISSION" -> new Admission(sejour(c));
            case "SORTIE" -> new Sortie(identifiant(c, "sejour"), motif(c), instant(c, "date"));
            case "RECENSEMENT" -> {
                String etape = obligatoire(c, "etape");
                if (!etape.equals("debut") && !etape.equals("fin")) throw new FormatInvalideException("etape : debut ou fin");
                yield new Recensement(etape.equals("debut"), identifiant(c, "unite"));
            }
            default -> throw new FormatInvalideException("message inconnu : " + p[0]);
        };
    }

    private static Sejour sejour(Map<String, String> c) throws FormatInvalideException {
        String sexe = obligatoire(c, "sexe");
        if (!sexe.equals("F") && !sexe.equals("M")) throw new FormatInvalideException("sexe : F ou M");
        LocalDate naissance;
        int taille;
        double poids;
        try {
            naissance = LocalDate.parse(obligatoire(c, "naissance"));
            taille = Integer.parseInt(c.getOrDefault("taille", "0"));
            poids = Double.parseDouble(c.getOrDefault("poids", "0"));
        } catch (RuntimeException e) {
            throw new FormatInvalideException("date ou nombre invalide dans l'admission");
        }
        if (taille < 0 || taille > 260 || poids < 0 || poids > 400) throw new FormatInvalideException("taille ou poids invraisemblable");
        String nir = texte(c, "nir");
        if (!nir.isEmpty() && !nir.matches("\\d{15}")) throw new FormatInvalideException("nir : 15 chiffres");
        Patient patient = new Patient(identifiant(c, "ipp"), texteObligatoire(c, "nom"), texteObligatoire(c, "prenom"),
                sexe, naissance, nir, texte(c, "groupe"), taille, poids, texte(c, "tel"), texte(c, "adresse"),
                texte(c, "cp"), texte(c, "ville"), texte(c, "allergies"), texte(c, "atcd"), texte(c, "traitement"),
                texte(c, "medecinTraitant"), texte(c, "prevenir"), texte(c, "lien"), texte(c, "telPrevenir"));
        String appareil = c.get("appareil");
        if (appareil != null && !CodecMessage.IDENTIFIANT.matcher(appareil).matches()) {
            throw new FormatInvalideException("appareil : identifiant invalide");
        }
        String pathologie = identifiant(c, "pathologie");
        return new Sejour(identifiant(c, "sejour"), patient, identifiant(c, "unite"), identifiant(c, "chambre"),
                c.containsKey("lit") ? identifiant(c, "lit") : "A", appareil, pathologie, texte(c, "motif"),
                texte(c, "medecin"), texte(c, "entree"), instant(c, "admission"),
                c.containsKey("sortiePrevue") ? instant(c, "sortiePrevue") : null, null, null);
    }

    private static MotifSortie motif(Map<String, String> c) throws FormatInvalideException {
        try {
            return MotifSortie.valueOf(obligatoire(c, "motif"));
        } catch (IllegalArgumentException e) {
            throw new FormatInvalideException("motif de sortie inconnu");
        }
    }

    private static String obligatoire(Map<String, String> c, String cle) throws FormatInvalideException {
        String v = c.get(cle);
        if (v == null || v.isEmpty()) throw new FormatInvalideException("champ manquant : " + cle);
        return v;
    }

    private static String identifiant(Map<String, String> c, String cle) throws FormatInvalideException {
        String v = obligatoire(c, cle);
        if (!CodecMessage.IDENTIFIANT.matcher(v).matches()) throw new FormatInvalideException(cle + " : identifiant invalide");
        return v;
    }

    private static String texte(Map<String, String> c, String cle) throws FormatInvalideException {
        String v = c.getOrDefault(cle, "");
        if (!TEXTE.matcher(v).matches()) throw new FormatInvalideException(cle + " : caractères interdits ou trop long");
        return v;
    }

    private static String texteObligatoire(Map<String, String> c, String cle) throws FormatInvalideException {
        String v = texte(c, cle);
        if (v.isBlank()) throw new FormatInvalideException("champ manquant : " + cle);
        return v;
    }

    private static Instant instant(Map<String, String> c, String cle) throws FormatInvalideException {
        try {
            return Instant.ofEpochMilli(Long.parseLong(obligatoire(c, cle)));
        } catch (NumberFormatException e) {
            throw new FormatInvalideException(cle + " : date invalide");
        }
    }
}
