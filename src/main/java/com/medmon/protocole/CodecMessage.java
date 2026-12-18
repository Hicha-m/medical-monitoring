package com.medmon.protocole;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;

import java.time.Instant;
import java.util.Locale;

/**
 * Format des messages appareil → serveur : une ligne texte par mesure, terminée par '\n'.
 * <pre>MESURE|v1|appareilId|patientId|chambre|TYPE|valeur|horodatageEpochMillis</pre>
 * Exemple : {@code MESURE|v1|APP-101|PAT-001|101|FREQUENCE_CARDIAQUE|72.0|1766080000000}
 * Les identifiants ne doivent pas contenir '|'. Voir docs/protocole.md.
 */
public final class CodecMessage {
    public static final String ENTETE = "MESURE";
    public static final String VERSION = "v1";
    private static final String SEP = "|";
    /**
     * Identifiants (appareil, patient, chambre) : lettres, chiffres, '-' et '_', 32 caractères au plus.
     * Rien d'autre n'entre dans le système : pas de balise HTML (affichage), de saut de ligne (journaux)
     * ni de caractère de contrôle, quelle que soit la façon dont ils seront réutilisés plus loin.
     */
    public static final java.util.regex.Pattern IDENTIFIANT = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,32}");

    private CodecMessage() {}

    public static String encoder(Mesure m) {
        return String.join(SEP, ENTETE, VERSION, m.appareilId(), m.patientId(), m.chambre(),
                m.type().name(), String.format(Locale.ROOT, "%.2f", m.valeur()),
                Long.toString(m.horodatage().toEpochMilli()));
    }

    public static Mesure decoder(String ligne) throws FormatInvalideException {
        if (ligne == null || ligne.isBlank()) throw new FormatInvalideException("ligne vide");
        String[] p = ligne.strip().split("\\|", -1);
        if (p.length != 8) throw new FormatInvalideException("8 champs attendus, " + p.length + " reçus");
        if (!ENTETE.equals(p[0])) throw new FormatInvalideException("entête inconnue : " + p[0]);
        if (!VERSION.equals(p[1])) throw new FormatInvalideException("version non supportée : " + p[1]);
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
        return new Mesure(p[2], p[3], p[4], type, valeur, Instant.ofEpochMilli(millis));
    }
}
