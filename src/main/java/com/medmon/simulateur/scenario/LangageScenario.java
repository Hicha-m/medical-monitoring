package com.medmon.simulateur.scenario;

import com.medmon.modele.TypeParametre;
import com.medmon.simulateur.EtatPatient;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Petit langage des scénarios de la régie : une action par ligne, précédée de l'instant où elle a lieu.
 * Lisible par un humain, écrit dans un fichier ou dans l'éditeur du panneau, et le même pour les boutons
 * du panneau (chaque bouton envoie une ligne).
 * <pre>
 * &#64;titre     Arrêt cardiaque
 * &#64;categorie urgence
 * &#64;attendu   alerte CRITIQUE FC en moins de 5 s
 * # commentaire
 * 0      FC 170 en 15s        consigne : la FC monte à 170 bpm en 15 s, puis y reste
 * 15s    FC 0 en 5s
 * +5s    SPO2 coupe           « +5s » : 5 s après l'étape précédente
 * 1m30s  tout auto en 30s     retour progressif au simulateur automatique
 * </pre>
 * <b>Instant</b> (facultatif, sinon celui de l'étape précédente) : {@code 0}, {@code 12} (secondes), {@code 500ms},
 * {@code 12s}, {@code 2m}, {@code 1m30s}, {@code 1h} ; précédé de {@code +} : relatif à l'étape précédente.
 * <p><b>Paramètres</b> : FC, SPO2, PAS, PAD, FR, TEMP (ou le nom complet, ex. FREQUENCE_CARDIAQUE) ;
 * {@code PA 80/45} règle systolique et diastolique ensemble.</p>
 * <b>Actions</b> :
 * <ul>
 *   <li>{@code FC 140 [en 30s]}, {@code FC +40 [en 30s]}, {@code FC -20} : consigne absolue ou relative ;</li>
 *   <li>{@code FC auto [en 10s]}, {@code tout auto [en 10s]} : retour au simulateur automatique ;</li>
 *   <li>{@code FC episode haut|bas} : épisode aléatoire du simulateur ;</li>
 *   <li>{@code FC coupe}, {@code FC retabli}, {@code tout coupe}, {@code tout retabli} : capteur débranché, rebranché ;</li>
 *   <li>{@code FC brut 500} : une mesure brute, sans passer par le simulateur (capteur défectueux) ;</li>
 *   <li>{@code silence}, {@code reprise} : appareil figé (connecté mais muet), puis reprise ;</li>
 *   <li>{@code reseau coupe [20s]}, {@code reseau retabli} : coupure réseau ;</li>
 *   <li>{@code ligne invalide}, {@code rafale 100}, {@code horloge +60s} / {@code horloge 0},
 *       {@code usurpe patient PAT-002}, {@code usurpe appareil APP-999} : pannes et attaques ;</li>
 *   <li>{@code anomalies 0.01} : probabilité d'épisode aléatoire par mesure (0 : patient stable) ;</li>
 *   <li>{@code normal [en 10s]} : tout revient à la normale ; {@code note texte} : repère dans le journal.</li>
 * </ul>
 * Toutes les erreurs sont signalées d'un coup, avec leur numéro de ligne.
 */
public final class LangageScenario {
    /** Durée maximale d'un scénario : au-delà, c'est probablement une faute de frappe (« 30m » pour « 30s »). */
    public static final long DUREE_MAX_MS = 24L * 3600 * 1000;
    public static final int RAFALE_MAX = 1000;
    public static final int ETAPES_MAX = 2000;

    private static final Pattern INSTANT = Pattern.compile("\\+?(?:\\d+(?:[.,]\\d+)?(?:ms|min|h|m|s)?)+");
    private static final Pattern MORCEAU_DUREE = Pattern.compile("(\\d+(?:[.,]\\d+)?)(ms|min|h|m|s)?");
    private static final Pattern NOMBRE = Pattern.compile("[+-]?\\d+(?:[.,]\\d+)?");
    private static final Pattern IDENTIFIANT = Pattern.compile("[A-Za-z0-9_-]{1,32}");

    private static final Map<String, TypeParametre> CODES = Map.ofEntries(
            Map.entry("FC", TypeParametre.FREQUENCE_CARDIAQUE),
            Map.entry("SPO2", TypeParametre.SATURATION_OXYGENE),
            Map.entry("PAS", TypeParametre.PRESSION_SYSTOLIQUE),
            Map.entry("PAD", TypeParametre.PRESSION_DIASTOLIQUE),
            Map.entry("FR", TypeParametre.FREQUENCE_RESPIRATOIRE),
            Map.entry("TEMP", TypeParametre.TEMPERATURE),
            Map.entry("T", TypeParametre.TEMPERATURE));

    private LangageScenario() {}

    /** Code court d'un paramètre (FC, SPO2...). */
    public static String code(TypeParametre t) {
        return switch (t) {
            case FREQUENCE_CARDIAQUE -> "FC";
            case SATURATION_OXYGENE -> "SPO2";
            case PRESSION_SYSTOLIQUE -> "PAS";
            case PRESSION_DIASTOLIQUE -> "PAD";
            case FREQUENCE_RESPIRATOIRE -> "FR";
            case TEMPERATURE -> "TEMP";
        };
    }

    /** Erreurs de syntaxe d'un scénario, une par ligne fautive. */
    public static final class ErreurScenario extends Exception {
        private final List<String> erreurs;

        ErreurScenario(List<String> erreurs) {
            super(String.join("\n", erreurs));
            this.erreurs = List.copyOf(erreurs);
        }

        public List<String> erreurs() { return erreurs; }
    }

    /** Lit un scénario ; lève {@link ErreurScenario} avec toutes les erreurs trouvées. */
    public static Scenario lire(String id, String texte) throws ErreurScenario {
        List<String> erreurs = new ArrayList<>();
        List<Scenario.Etape> etapes = new ArrayList<>();
        String titre = id, categorie = "personnalise", description = "", attendu = "";
        long instant = 0;
        String[] lignes = texte.split("\\R", -1);
        for (int n = 1; n <= lignes.length; n++) {
            String ligne = lignes[n - 1].strip();
            if (ligne.isEmpty() || ligne.startsWith("#")) continue;
            if (ligne.startsWith("@")) {
                int esp = ligne.indexOf(' ');
                String cle = (esp < 0 ? ligne.substring(1) : ligne.substring(1, esp)).toLowerCase(Locale.ROOT);
                String valeur = esp < 0 ? "" : ligne.substring(esp + 1).strip();
                switch (cle) {
                    case "titre" -> titre = valeur;
                    case "categorie" -> categorie = valeur.toLowerCase(Locale.ROOT);
                    case "description" -> description = description.isEmpty() ? valeur : description + " " + valeur;
                    case "attendu" -> attendu = attendu.isEmpty() ? valeur : attendu + " " + valeur;
                    default -> erreurs.add("ligne " + n + " : directive inconnue @" + cle
                            + " (attendu : @titre, @categorie, @description, @attendu)");
                }
                continue;
            }
            try {
                String[] mots = ligne.split("\\s+");
                int i = 0;
                if (INSTANT.matcher(mots[0]).matches()) {
                    long d = duree(mots[0].startsWith("+") ? mots[0].substring(1) : mots[0]);
                    instant = mots[0].startsWith("+") ? instant + d : d;
                    i = 1;
                }
                if (instant > DUREE_MAX_MS) throw new IllegalArgumentException("instant au-delà de 24 h");
                if (i >= mots.length) throw new IllegalArgumentException("action manquante après l'instant");
                for (Action a : action(mots, i, ligne)) etapes.add(new Scenario.Etape(instant, a, n));
                if (etapes.size() > ETAPES_MAX) throw new IllegalArgumentException("plus de " + ETAPES_MAX + " étapes");
            } catch (IllegalArgumentException e) {
                erreurs.add("ligne " + n + " : " + e.getMessage() + " — « " + ligne + " »");
            }
        }
        if (!erreurs.isEmpty()) throw new ErreurScenario(erreurs);
        if (etapes.isEmpty()) throw new ErreurScenario(List.of("aucune action"));
        etapes.sort(Comparator.comparingLong(Scenario.Etape::instantMs));   // tri stable : l'ordre des lignes est gardé
        return new Scenario(id, titre, categorie, description, attendu, etapes, texte);
    }

    private static List<Action> action(String[] m, int i, String ligne) {
        String mot = m[i].toLowerCase(Locale.ROOT);
        int reste = m.length - i - 1;
        switch (mot) {
            case "silence" -> { fin(m, i + 1); return List.of(new Action.Silence(true)); }
            case "reprise" -> { fin(m, i + 1); return List.of(new Action.Silence(false)); }
            case "note" -> {
                String texte = ligne.substring(ligne.toLowerCase(Locale.ROOT).indexOf("note") + 4).strip();
                if (texte.length() > 200) throw new IllegalArgumentException("note de plus de 200 caractères");
                return List.of(new Action.Note(texte));
            }
            case "normal" -> { return List.of(new Action.Reinitialiser(optionEn(m, i + 1))); }
            case "reseau", "réseau" -> {
                exiger(reste >= 1, "reseau coupe [durée] ou reseau retabli");
                String quoi = m[i + 1].toLowerCase(Locale.ROOT);
                if (quoi.equals("retabli") || quoi.equals("rétabli")) { fin(m, i + 2); return List.of(new Action.Reseau(false, null)); }
                exiger(quoi.equals("coupe") || quoi.equals("coupé"), "reseau coupe [durée] ou reseau retabli");
                if (reste == 1) return List.of(new Action.Reseau(true, null));
                fin(m, i + 3);
                return List.of(new Action.Reseau(true, duree(m[i + 2])));
            }
            case "ligne" -> {
                exiger(reste == 1 && m[i + 1].equalsIgnoreCase("invalide"), "« ligne invalide »");
                return List.of(new Action.LigneInvalide());
            }
            case "rafale" -> {
                exiger(reste == 1, "rafale <nombre>");
                int n = entier(m[i + 1]);
                exiger(n >= 1 && n <= RAFALE_MAX, "rafale entre 1 et " + RAFALE_MAX);
                return List.of(new Action.Rafale(n));
            }
            case "horloge" -> {
                exiger(reste == 1, "horloge +60s, horloge -2m ou horloge 0");
                String v = m[i + 1];
                int signe = v.startsWith("-") ? -1 : 1;
                String abs = v.replaceFirst("^[+-]", "");
                exiger(INSTANT.matcher(abs).matches(), "décalage d'horloge illisible : " + v);
                return List.of(new Action.Horloge(signe * duree(abs)));
            }
            case "usurpe" -> {
                exiger(reste == 2, "usurpe patient PAT-xxx ou usurpe appareil APP-xxx");
                String qui = m[i + 2];
                exiger(IDENTIFIANT.matcher(qui).matches(), "identifiant invalide : " + qui);
                return switch (m[i + 1].toLowerCase(Locale.ROOT)) {
                    case "patient" -> List.of(new Action.UsurpePatient(qui));
                    case "appareil" -> List.of(new Action.UsurpeAppareil(qui));
                    default -> throw new IllegalArgumentException("usurpe patient ... ou usurpe appareil ...");
                };
            }
            case "anomalies" -> {
                exiger(reste == 1, "anomalies <probabilité entre 0 et 1>");
                double p = decimal(m[i + 1]);
                exiger(p >= 0 && p <= 1, "probabilité entre 0 et 1");
                return List.of(new Action.Anomalies(p));
            }
            case "tout" -> {
                exiger(reste >= 1, "tout auto [en durée], tout coupe ou tout retabli");
                String quoi = m[i + 1].toLowerCase(Locale.ROOT);
                return switch (quoi) {
                    case "auto" -> List.of(new Action.Auto(null, optionEn(m, i + 2)));
                    case "coupe", "coupé" -> { fin(m, i + 2); yield List.of(new Action.Capteur(null, true)); }
                    case "retabli", "rétabli" -> { fin(m, i + 2); yield List.of(new Action.Capteur(null, false)); }
                    default -> throw new IllegalArgumentException("tout auto, tout coupe ou tout retabli");
                };
            }
            case "pa" -> {
                exiger(reste >= 1, "PA <systolique>/<diastolique> [en durée] ou PA auto");
                String v = m[i + 1].toLowerCase(Locale.ROOT);
                if (v.equals("auto")) {
                    long t = optionEn(m, i + 2);
                    return List.of(new Action.Auto(TypeParametre.PRESSION_SYSTOLIQUE, t), new Action.Auto(TypeParametre.PRESSION_DIASTOLIQUE, t));
                }
                String[] sd = v.split("/");
                exiger(sd.length == 2, "PA <systolique>/<diastolique>, ex. PA 80/45");
                long t = optionEn(m, i + 2);
                return List.of(consigne(TypeParametre.PRESSION_SYSTOLIQUE, sd[0], t), consigne(TypeParametre.PRESSION_DIASTOLIQUE, sd[1], t));
            }
            default -> {
                TypeParametre type = parametre(m[i]);
                exiger(reste >= 1, "que faire de " + m[i] + " ? (valeur, auto, coupe, retabli, brut, episode)");
                String v = m[i + 1].toLowerCase(Locale.ROOT);
                switch (v) {
                    case "auto" -> { return List.of(new Action.Auto(type, optionEn(m, i + 2))); }
                    case "coupe", "coupé" -> { fin(m, i + 2); return List.of(new Action.Capteur(type, true)); }
                    case "retabli", "rétabli" -> { fin(m, i + 2); return List.of(new Action.Capteur(type, false)); }
                    case "brut" -> {
                        exiger(reste == 2, code(type) + " brut <valeur>");
                        return List.of(new Action.Brut(type, decimal(m[i + 2])));
                    }
                    case "episode", "épisode" -> {
                        exiger(reste == 2, code(type) + " episode haut|bas");
                        return switch (m[i + 2].toLowerCase(Locale.ROOT)) {
                            case "haut" -> List.of(new Action.Episode(type, EtatPatient.EPISODE_HAUT));
                            case "bas" -> List.of(new Action.Episode(type, EtatPatient.EPISODE_BAS));
                            default -> throw new IllegalArgumentException("episode haut ou episode bas");
                        };
                    }
                    default -> { return List.of(consigne(type, m[i + 1], optionEn(m, i + 2))); }
                }
            }
        }
    }

    private static Action consigne(TypeParametre type, String valeur, long transition) {
        exiger(NOMBRE.matcher(valeur).matches(), "valeur illisible pour " + code(type) + " : " + valeur);
        double v = decimal(valeur);
        boolean relative = valeur.startsWith("+") || valeur.startsWith("-");
        if (!relative) {
            exiger(v >= 0 && v <= type.plausibleMax() * 2, code(type) + " : valeur hors de [0, " + Action.nombre(type.plausibleMax() * 2) + "]"
                    + " (pour une valeur impossible volontaire : " + code(type) + " brut <valeur>)");
        }
        return new Action.Consigne(type, v, relative, transition);
    }

    /** « en 30s » facultatif à la position i ; 0 s'il est absent. */
    private static long optionEn(String[] m, int i) {
        if (i >= m.length) return 0;
        exiger(m[i].equalsIgnoreCase("en") && i + 1 < m.length, "attendu « en <durée> », trouvé « " + m[i] + " »");
        fin(m, i + 2);
        return duree(m[i + 1]);
    }

    private static void fin(String[] m, int i) {
        exiger(i >= m.length, "mot en trop : « " + (i < m.length ? m[i] : "") + " »");
    }

    public static TypeParametre parametre(String mot) {
        String u = mot.toUpperCase(Locale.ROOT);
        TypeParametre t = CODES.get(u);
        if (t != null) return t;
        try {
            return TypeParametre.valueOf(u);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("action ou paramètre inconnu : « " + mot
                    + " » (paramètres : FC, SPO2, PAS, PAD, PA, FR, TEMP)");
        }
    }

    /** Durée : « 30 » (secondes), « 500ms », « 30s », « 2m », « 2min », « 1h », « 1m30s ». */
    public static long duree(String texte) {
        exiger(texte != null && !texte.isEmpty() && INSTANT.matcher(texte).matches() && !texte.startsWith("+"),
                "durée illisible : « " + texte + " » (ex. 30s, 2m, 1m30s, 500ms)");
        Matcher mm = MORCEAU_DUREE.matcher(texte);
        double total = 0;
        while (mm.find()) {
            double v = Double.parseDouble(mm.group(1).replace(',', '.'));
            String u = mm.group(2) == null ? "s" : mm.group(2);
            total += v * switch (u) {
                case "ms" -> 1;
                case "s" -> 1000;
                case "m", "min" -> 60_000;
                case "h" -> 3_600_000;
                default -> throw new IllegalArgumentException("unité inconnue : " + u);
            };
        }
        exiger(total <= DUREE_MAX_MS, "durée au-delà de 24 h : " + texte);
        return Math.round(total);
    }

    private static int entier(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("nombre entier attendu : " + s);
        }
    }

    private static double decimal(String s) {
        try {
            double d = Double.parseDouble(s.replace(',', '.'));
            if (Double.isNaN(d) || Double.isInfinite(d)) throw new NumberFormatException();
            return d;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("nombre attendu : " + s);
        }
    }

    private static void exiger(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
