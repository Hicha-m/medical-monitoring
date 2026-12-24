package com.medmon.protocole;

import com.medmon.modele.Onde;
import com.medmon.modele.TypeOnde;

import java.time.Instant;
import java.util.Base64;

/**
 * Morceau de courbe (ECG, pouls) sur la même connexion que les mesures, une ligne par morceau :
 * <pre>ONDE|v1|appareilId|patientId|chambre|TYPE|pasMs|horodatageEpochMillis|échantillons en base64</pre>
 * Entête à part : une courbe ne compte ni comme une mesure ni dans leur numérotation. Un morceau perdu se voit à
 * l'horodatage : le suivant ne commence pas là où le précédent finit. Voir docs/protocole.md et l'ADR 0035.
 */
public final class CodecOnde {
    public static final String ENTETE = "ONDE";
    public static final String VERSION = "v1";
    private static final String PREFIXE = ENTETE + "|";
    /** 1 s à 500 Hz : la ligne reste sous reception.tailleMaxLigne. */
    static final int ECHANTILLONS_MAX = 500;
    static final int PAS_MIN_MS = 2, PAS_MAX_MS = 40;

    private CodecOnde() {}

    public static boolean estOnde(String ligne) { return ligne.startsWith(PREFIXE); }

    public static String encoder(Onde o) {
        return String.join("|", ENTETE, VERSION, o.appareilId(), o.patientId(), o.chambre(), o.type().name(),
                Integer.toString(o.pasMs()), Long.toString(o.debut().toEpochMilli()),
                Base64.getEncoder().withoutPadding().encodeToString(o.echantillons()));
    }

    public static Onde decoder(String ligne) throws FormatInvalideException {
        String[] p = ligne.split("\\|", -1);
        if (p.length != 9) throw new FormatInvalideException("onde : 9 champs attendus, " + p.length + " reçus");
        if (!ENTETE.equals(p[0])) throw new FormatInvalideException("entête inconnue : " + p[0]);
        if (!VERSION.equals(p[1])) throw new FormatInvalideException("version d'onde non supportée : " + p[1]);
        for (int i = 2; i <= 4; i++) {
            if (!CodecMessage.IDENTIFIANT.matcher(p[i]).matches()) {
                throw new FormatInvalideException("onde : champ " + i + " invalide");
            }
        }
        try {
            TypeOnde type = TypeOnde.valueOf(p[5]);
            int pas = Integer.parseInt(p[6]);
            byte[] octets = Base64.getDecoder().decode(p[8]);
            if (pas < PAS_MIN_MS || pas > PAS_MAX_MS) throw new FormatInvalideException("onde : pas de " + pas + " ms refusé");
            if (octets.length == 0 || octets.length > ECHANTILLONS_MAX) {
                throw new FormatInvalideException("onde : " + octets.length + " échantillons, 1 à " + ECHANTILLONS_MAX + " attendus");
            }
            return new Onde(p[2], p[3], p[4], type, Instant.ofEpochMilli(Long.parseLong(p[7])), pas, octets);
        } catch (IllegalArgumentException e) {   // type, nombre ou base64
            throw new FormatInvalideException("onde invalide : " + e.getMessage());
        }
    }
}
