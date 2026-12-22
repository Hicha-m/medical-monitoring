package com.medmon.config;

import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.traitement.ReglesAlerte;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Configuration du programme, lue en trois couches (la suivante surcharge la précédente) :
 * <ol>
 *   <li>{@code config.properties} du classpath : toutes les clés, avec leurs valeurs par défaut et leur justification ;</li>
 *   <li>un fichier externe éventuel, passé en argument ({@code java ... Application mon-service.properties}) ;</li>
 *   <li>les variables d'environnement {@code MEDMON_<CLE>} ({@code MEDMON_DB_URL} pour {@code db.url}).</li>
 * </ol>
 * Les lectures typées vérifient les bornes : une valeur absurde (port 0, pool de 0 connexion, seuil min &gt; max)
 * arrête le programme au démarrage avec un message clair, plutôt que de provoquer une panne plus tard.
 * {@link #valider()} vérifie d'un coup toutes les clés connues et liste toutes les erreurs.
 */
public final class Configuration {
    private final Properties props;

    private Configuration(Properties props) { this.props = props; }

    public static Configuration charger(Path fichierExterne) {
        Properties p = new Properties();
        try (InputStream in = Configuration.class.getResourceAsStream("/config.properties")) {
            if (in != null) p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new ConfigurationInvalideException("config.properties illisible : " + e.getMessage());
        }
        if (fichierExterne != null) {
            if (!Files.exists(fichierExterne)) {
                throw new ConfigurationInvalideException("fichier de configuration introuvable : " + fichierExterne);
            }
            try (Reader r = Files.newBufferedReader(fichierExterne, StandardCharsets.UTF_8)) {
                p.load(r);
            } catch (IOException e) {
                throw new ConfigurationInvalideException("fichier de configuration illisible : " + fichierExterne);
            }
        }
        for (String cle : p.stringPropertyNames()) {
            String env = System.getenv(variableEnvironnement(cle));
            if (env != null) p.setProperty(cle, env);
        }
        return new Configuration(p);
    }

    static String variableEnvironnement(String cle) {
        return "MEDMON_" + cle.toUpperCase(Locale.ROOT).replace('.', '_');
    }

    public static Configuration depuis(Properties p) { return new Configuration(p); }

    /** Copie modifiable des propriétés (pour dériver une configuration, par exemple dans les bancs d'essai). */
    public Properties proprietes() {
        Properties copie = new Properties();
        copie.putAll(props);
        return copie;
    }

    // ------------------------------------------------------------------ lectures typées

    public String texte(String cle) {
        String v = props.getProperty(cle);
        if (v == null || v.isBlank()) throw new ConfigurationInvalideException("clé de configuration manquante : " + cle);
        return v.strip();
    }

    public String texte(String cle, String defaut) {
        String v = props.getProperty(cle);
        return v == null ? defaut : v.strip();
    }

    public int entier(String cle) {
        String v = texte(cle);
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new ConfigurationInvalideException(cle + " : entier attendu, reçu « " + v + " »");
        }
    }

    /** Entier obligatoire compris entre min et max inclus. */
    public int entier(String cle, int min, int max) {
        int v = entier(cle);
        if (v < min || v > max) {
            throw new ConfigurationInvalideException(cle + " = " + v + " : valeur attendue entre " + min + " et " + max);
        }
        return v;
    }

    /** Entier facultatif : la valeur par défaut s'applique si la clé est absente. */
    public int entier(String cle, int defaut, int min, int max) {
        return props.getProperty(cle) == null ? defaut : entier(cle, min, max);
    }

    public double decimal(String cle) {
        String v = texte(cle);
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            throw new ConfigurationInvalideException(cle + " : nombre attendu, reçu « " + v + " »");
        }
    }

    public double decimal(String cle, double min, double max) {
        double v = decimal(cle);
        if (!(v >= min && v <= max)) {
            throw new ConfigurationInvalideException(cle + " = " + v + " : valeur attendue entre " + min + " et " + max);
        }
        return v;
    }

    public boolean booleen(String cle, boolean defaut) {
        String v = props.getProperty(cle);
        if (v == null) return defaut;
        return switch (v.strip().toLowerCase(Locale.ROOT)) {
            case "true", "oui", "1" -> true;
            case "false", "non", "0" -> false;
            default -> throw new ConfigurationInvalideException(cle + " : true ou false attendu, reçu « " + v + " »");
        };
    }

    /** Valeur obligatoire parmi une liste fermée (comparaison sans casse), renvoyée en minuscules. */
    public String choix(String cle, String... valeurs) {
        String v = texte(cle).toLowerCase(Locale.ROOT);
        for (String possible : valeurs) if (possible.equals(v)) return v;
        throw new ConfigurationInvalideException(cle + " = « " + v + " » : valeurs possibles " + Arrays.toString(valeurs));
    }

    /** Seuils lus sous les clés seuil.&lt;TYPE&gt;.min et seuil.&lt;TYPE&gt;.max ; min doit être &lt; max. */
    public Map<TypeParametre, Seuil> seuils() {
        Map<TypeParametre, Seuil> s = new EnumMap<>(TypeParametre.class);
        for (TypeParametre t : TypeParametre.values()) {
            String cleMin = "seuil." + t.name() + ".min";
            String cleMax = "seuil." + t.name() + ".max";
            boolean aMin = props.getProperty(cleMin) != null;
            boolean aMax = props.getProperty(cleMax) != null;
            if (aMin != aMax) {
                throw new ConfigurationInvalideException("seuil incomplet pour " + t.name() + " : il faut "
                        + cleMin + " et " + cleMax);
            }
            if (!aMin) continue;
            double min = decimal(cleMin);
            double max = decimal(cleMax);
            if (!(min < max)) {
                throw new ConfigurationInvalideException("seuil " + t.name() + " : min (" + min + ") doit être < max (" + max + ")");
            }
            double critiqueMin = seuilCritique("seuil." + t.name() + ".critiqueMin");
            double critiqueMax = seuilCritique("seuil." + t.name() + ".critiqueMax");
            if (!Double.isNaN(critiqueMin) && critiqueMin > min) {
                throw new ConfigurationInvalideException("seuil " + t.name() + " : critiqueMin (" + critiqueMin
                        + ") doit être ≤ min (" + min + ")");
            }
            if (!Double.isNaN(critiqueMax) && critiqueMax < max) {
                throw new ConfigurationInvalideException("seuil " + t.name() + " : critiqueMax (" + critiqueMax
                        + ") doit être ≥ max (" + max + ")");
            }
            s.put(t, new Seuil(t, min, max, critiqueMin, critiqueMax));
        }
        return s;
    }

    /** Seuil critique optionnel : NaN si la clé est absente. */
    private double seuilCritique(String cle) {
        return props.getProperty(cle) == null ? Double.NaN : decimal(cle);
    }

    /**
     * Règles contre les fausses alertes (clés alertes.*) et marges d'hystérésis
     * (clés alertes.hysteresis.&lt;TYPE&gt;, 0 si absente).
     */
    public ReglesAlerte reglesAlerte() {
        Map<TypeParametre, Double> marges = new EnumMap<>(TypeParametre.class);
        for (TypeParametre t : TypeParametre.values()) {
            String cle = "alertes.hysteresis." + t.name();
            if (props.getProperty(cle) != null) marges.put(t, decimal(cle, 0, 1_000));
        }
        return new ReglesAlerte(
                Duration.ofMillis(entier("alertes.delaiConfirmationMs", 0, 0, 3_600_000)),
                Duration.ofMillis(entier("alertes.delaiConfirmationCritiqueMs", 0, 0, 3_600_000)),
                Duration.ofMillis(entier("alertes.delaiRetourMs", 0, 0, 3_600_000)),
                marges,
                Duration.ofMillis(entier("alertes.delaiPerteSignalMs", 0, 0, 3_600_000)),
                dureesParType("alertes.delaiConfirmationMs."),
                dureesParType("alertes.delaiPerteSignalMs."));
    }

    /** Délais d'escalade des alertes non acquittées (clés escalade.&lt;gravité&gt;.*, ADR 0023) ; 0 = niveau supprimé. */
    public com.medmon.traitement.Escalade.Delais delaisEscalade(com.medmon.modele.Gravite gravite) {
        boolean critique = gravite == com.medmon.modele.Gravite.CRITIQUE;
        String prefixe = "escalade." + (critique ? "critique" : "avertissement");
        try {
            return new com.medmon.traitement.Escalade.Delais(
                    Duration.ofSeconds(entier(prefixe + ".rappelSecondes", critique ? 60 : 300, 0, 86_400)),
                    Duration.ofSeconds(entier(prefixe + ".medecinSecondes", critique ? 180 : 900, 0, 86_400)));
        } catch (IllegalArgumentException e) {
            throw new ConfigurationInvalideException(prefixe + " : " + e.getMessage());
        }
    }

    /** Délais optionnels par paramètre : &lt;prefixe&gt;&lt;TYPE&gt; en millisecondes. */
    private Map<TypeParametre, Duration> dureesParType(String prefixe) {
        Map<TypeParametre, Duration> r = new EnumMap<>(TypeParametre.class);
        for (TypeParametre t : TypeParametre.values()) {
            if (props.getProperty(prefixe + t.name()) != null) {
                r.put(t, Duration.ofMillis(entier(prefixe + t.name(), 0, 3_600_000)));
            }
        }
        return r;
    }

    // ------------------------------------------------------------------ validation globale

    /**
     * Vérifie toutes les clés lues par le programme du poste de surveillance et renvoie
     * la liste des erreurs (vide si tout va bien). Appelée au démarrage : on corrige tout d'un coup.
     */
    /** Taille en octets (« 1Go », « 512Mo », 0 = sans limite). */
    public long taille(String cle, String defaut) {
        try {
            return com.medmon.persistance.Octets.lire(texte(cle, defaut));
        } catch (IllegalArgumentException e) {
            throw new ConfigurationInvalideException(cle + " : " + e.getMessage());
        }
    }

    /** Durées et budgets de conservation des mesures brutes et des résumés (ADR 0014, ADR 0016, ADR 0018). */
    public com.medmon.persistance.Conservation.Regles reglesConservation() {
        try {
            return new com.medmon.persistance.Conservation.Regles(
                    Duration.ofHours(entier("conservation.mesuresBrutesHeures", 0, 0, 87_600)),
                    Duration.ofDays(entier("conservation.agregatsJours", 0, 0, 36_500)),
                    entier("conservation.lotSuppression", 5000, 1, 1_000_000),
                    taille("conservation.limiteBrutes", "1Go"),
                    taille("conservation.limiteTotale", "2Go"),
                    Duration.ofHours(entier("conservation.detailApresSortieHeures", 48, 0, 87_600)));
        } catch (IllegalArgumentException e) {
            throw new ConfigurationInvalideException("conservation : " + e.getMessage());
        }
    }

    public List<String> valider() {
        List<String> erreurs = new ArrayList<>();
        verifier(erreurs, () -> entier("reception.port", 0, 65535));
        verifier(erreurs, () -> entier("web.port", 0, 65535));
        verifier(erreurs, () -> texte("tls.keystore"));
        verifier(erreurs, () -> entier("reception.connexionsMax", 1, 1_000_000));
        verifier(erreurs, () -> entier("reception.tailleMaxLigne", 64, 1_000_000));
        verifier(erreurs, () -> entier("reception.delaiInactiviteMs", 0, 3_600_000));
        verifier(erreurs, () -> entier("reception.avanceMaxMs", 0, 3_600_000));
        verifier(erreurs, () -> entier("reception.retardMaxMs", 0, 86_400_000));
        verifier(erreurs, () -> entier("reception.mesuresMaxParSeconde", 0, 1_000_000));
        verifier(erreurs, () -> choix("reception.threads", "virtuels", "systeme"));
        verifier(erreurs, () -> choix("db.type", "postgresql", "sqlite", "memoire"));
        verifier(erreurs, () -> texte("db.url"));
        verifier(erreurs, () -> entier("db.pool.taille", 1, 1000));
        verifier(erreurs, () -> entier("db.pool.attenteMaxMs", 1, 600_000));
        verifier(erreurs, () -> choix("db.ecriture.mode", "directe", "lots"));
        verifier(erreurs, () -> entier("db.lots.taille", 1, 100_000));
        verifier(erreurs, () -> entier("db.lots.delaiMaxMs", 1, 60_000));
        verifier(erreurs, () -> entier("db.lots.capaciteFile", 1, 10_000_000));
        verifier(erreurs, () -> entier("sse.capaciteFileClient", 0, 1_000_000)); // 0 = synchrone (comparaison D-07)
        verifier(erreurs, () -> entier("sse.pingSecondes", 1, 3600));
        verifier(erreurs, () -> entier("sse.clientsMax", 1, 10_000));
        verifier(erreurs, this::seuils);
        verifier(erreurs, this::reglesAlerte);
        for (var g : com.medmon.modele.Gravite.values()) verifier(erreurs, () -> delaisEscalade(g));
        verifier(erreurs, () -> booleen("interop.active", true));
        verifier(erreurs, () -> choix("securite.mode", "developpement", "production"));
        verifier(erreurs, () -> choix("reception.certificatClient", "obligatoire", "desactive"));
        verifier(erreurs, () -> booleen("reception.verifierIdentiteAppareil", true));
        verifier(erreurs, () -> choix("web.connexion", "obligatoire", "desactivee"));
        verifier(erreurs, () -> texte("web.comptes"));
        verifier(erreurs, () -> entier("web.sessionHeures", 1, 168));
        verifier(erreurs, () -> booleen("db.chiffrement", false));
        verifier(erreurs, () -> entier("sauvegarde.ageMaxHeures", 26, 1, 8760));
        verifier(erreurs, () -> booleen("conservation.active", true));
        verifier(erreurs, () -> entier("conservation.intervalleSecondes", 60, 1, 86_400));
        verifier(erreurs, this::reglesConservation);
        try {
            if (estEnProduction()) erreurs.addAll(erreursProduction());
        } catch (RuntimeException ignoree) { /* déjà signalé plus haut */ }
        try {
            if (entier("db.lots.capaciteFile") < entier("db.lots.taille")) {
                erreurs.add("db.lots.capaciteFile doit être ≥ db.lots.taille");
            }
        } catch (RuntimeException ignoree) { /* déjà signalé plus haut */ }
        return erreurs;
    }

    public boolean estEnProduction() {
        return texte("securite.mode", "developpement").equals("production");
    }

    /** Règles supplémentaires du mode production : pas de secret par défaut, sécurité complète. */
    private List<String> erreursProduction() {
        List<String> e = new ArrayList<>();
        List<String> parDefaut = List.of("changeit", "medmon", "");
        for (String cle : List.of("tls.keystore.motdepasse", "tls.truststore.motdepasse", "db.motdepasse")) {
            if (parDefaut.contains(texte(cle, ""))) {
                e.add(cle + " : mot de passe par défaut interdit en production (passer par MEDMON_"
                        + cle.toUpperCase().replace('.', '_') + ")");
            }
        }
        if (!texte("reception.certificatClient", "").equals("obligatoire")) e.add("reception.certificatClient doit valoir obligatoire en production");
        if (!booleen("reception.verifierIdentiteAppareil", true)) e.add("reception.verifierIdentiteAppareil doit valoir true en production");
        if (!booleen("db.chiffrement", true)) e.add("db.chiffrement doit valoir true en production");
        if (!texte("web.connexion", "").equals("obligatoire")) e.add("web.connexion doit valoir obligatoire en production");
        return e;
    }

    /** Lève une exception listant toutes les erreurs de {@link #valider()}, s'il y en a. */
    public Configuration verifiee() {
        List<String> erreurs = valider();
        if (!erreurs.isEmpty()) {
            throw new ConfigurationInvalideException("configuration invalide :\n  - " + String.join("\n  - ", erreurs));
        }
        return this;
    }

    private static void verifier(List<String> erreurs, java.util.function.Supplier<?> lecture) {
        try {
            lecture.get();
        } catch (ConfigurationInvalideException e) {
            erreurs.add(e.getMessage());
        }
    }
}
