package com.medmon.protocole;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;

import java.time.Instant;
import java.util.Locale;

/**
 * Format des messages appareil → serveur : une ligne texte par mesure, terminée par '\n'.
 * <pre>MESURE|v2|appareilId|patientId|chambre|TYPE|valeur|horodatageEpochMillis|demarrageEpochMillis|sequence</pre>
 * Exemple : {@code MESURE|v2|APP-101|PAT-001|101|FREQUENCE_CARDIAQUE|72.00|1766080000000|1766070000000|4217}
 * La v1, sans les deux derniers champs, reste acceptée : ses pertes ne peuvent pas être comptées.
 * Les identifiants ne doivent pas contenir '|'. Voir docs/protocole.md.
 */
public final class CodecMessage {
    public static final String ENTETE = "MESURE";
    /** Mesure sans numéro. */
    public static final String VERSION = "v1";
    /** Mesure numérotée. */
    public static final String VERSION_NUMEROTEE = "v2";
    private static final String SEP = "|";
    /**
     * Identifiants (appareil, patient, chambre) : lettres, chiffres, '-' et '_', 32 caractères au plus.
     * Rien d'autre n'entre dans le système : pas de balise HTML (affichage), de saut de ligne (journaux)
     * ni de caractère de contrôle, quelle que soit la façon dont ils seront réutilisés plus loin.
     */
    public static final java.util.regex.Pattern IDENTIFIANT = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,32}");

    private CodecMessage() {}

    /** Un message décodé ; {@code numero} est null en v1. */
    public record Message(Mesure mesure, NumeroMessage numero) {}

    /** Ligne v1, sans numéro. */
    public static String encoder(Mesure m) { return encoder(VERSION, m); }

    /** Ligne v2, numérotée. */
    public static String encoder(Mesure m, NumeroMessage n) {
        return encoder(VERSION_NUMEROTEE, m) + SEP + n.demarrage() + SEP + n.sequence();
    }

    private static String encoder(String version, Mesure m) {
        return String.join(SEP, ENTETE, version, m.appareilId(), m.patientId(), m.chambre(),
                m.type().name(), String.format(Locale.ROOT, "%.2f", m.valeur()),
                Long.toString(m.horodatage().toEpochMilli()));
    }

    /** La mesure seule, quelle que soit la version. */
    public static Mesure decoder(String ligne) throws FormatInvalideException { return decoderMessage(ligne).mesure(); }

    public static Message decoderMessage(String ligne) throws FormatInvalideException {
        if (ligne == null || ligne.isBlank()) throw new FormatInvalideException("ligne vide");
        String[] p = ligne.strip().split("\\|", -1);
        if (!ENTETE.equals(p[0])) throw new FormatInvalideException("entête inconnue : " + p[0]);
        String version = p.length > 1 ? p[1] : "";
        boolean numerotee = VERSION_NUMEROTEE.equals(version);
        if (!numerotee && !VERSION.equals(version)) throw new FormatInvalideException("version non supportée : " + version);
        int attendus = numerotee ? 10 : 8;
        if (p.length != attendus) throw new FormatInvalideException(attendus + " champs attendus, " + p.length + " reçus");
        for (int i = 2; i <= 4; i++) {
            if (p[i].isBlank()) throw new FormatInvalideException("champ " + i + " vide");
            if (!IDENTIFIANT.matcher(p[i]).matches()) {
                throw new FormatInvalideException("champ " + i + " : caractères interdits ou plus de 32 caractères");
            }
        }
        TypeParametre type;
        try {
            type = TypeParametre.valueOf(p[5]);
        } catch (IllegalArgumentException e) {
            throw new FormatInvalideException("type inconnu : " + p[5]);
        }
        double valeur;
        long millis;
        try {
            valeur = Double.parseDouble(p[6]);
            millis = Long.parseLong(p[7]);
        } catch (NumberFormatException e) {
            throw new FormatInvalideException("nombre invalide : " + e.getMessage());
        }
        if (Double.isNaN(valeur) || Double.isInfinite(valeur)) throw new FormatInvalideException("valeur non finie");
        NumeroMessage numero = null;
        if (numerotee) {
            try {
                numero = new NumeroMessage(Long.parseLong(p[8]), Integer.parseInt(p[9]));
            } catch (IllegalArgumentException e) {   // dont NumberFormatException
                throw new FormatInvalideException("numéro invalide : " + e.getMessage());
            }
        }
        return new Message(new Mesure(p[2], p[3], p[4], type, valeur, Instant.ofEpochMilli(millis)), numero);
    }
}
