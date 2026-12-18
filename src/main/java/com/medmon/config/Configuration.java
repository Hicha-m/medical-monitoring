package com.medmon.config;

import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.Properties;

/**
 * Lit config.properties : d'abord celui du classpath (valeurs par défaut), puis un fichier
 * externe éventuel qui les surcharge, puis les variables d'environnement (MEDMON_DB_URL pour db.url).
 */
public final class Configuration {
    private final Properties props;

    private Configuration(Properties props) { this.props = props; }

    public static Configuration charger(Path fichierExterne) {
        Properties p = new Properties();
        try (InputStream in = Configuration.class.getResourceAsStream("/config.properties")) {
            if (in != null) p.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("config.properties illisible", e);
        }
        if (fichierExterne != null && Files.exists(fichierExterne)) {
            try (Reader r = Files.newBufferedReader(fichierExterne, StandardCharsets.UTF_8)) {
                p.load(r);
            } catch (IOException e) {
                throw new IllegalStateException("fichier de configuration illisible : " + fichierExterne, e);
            }
        }
        for (String cle : p.stringPropertyNames()) {
            String env = System.getenv("MEDMON_" + cle.toUpperCase().replace('.', '_'));
            if (env != null) p.setProperty(cle, env);
        }
        return new Configuration(p);
    }

    public static Configuration depuis(Properties p) { return new Configuration(p); }

    public String texte(String cle) {
        String v = props.getProperty(cle);
        if (v == null) throw new IllegalStateException("clé de configuration manquante : " + cle);
        return v.strip();
    }

    public String texte(String cle, String defaut) {
        String v = props.getProperty(cle);
        return v == null ? defaut : v.strip();
    }

    public int entier(String cle) { return Integer.parseInt(texte(cle)); }

    public double decimal(String cle) { return Double.parseDouble(texte(cle)); }

    /** Seuils lus sous les clés seuil.&lt;TYPE&gt;.min et seuil.&lt;TYPE&gt;.max. */
    public Map<TypeParametre, Seuil> seuils() {
        Map<TypeParametre, Seuil> s = new EnumMap<>(TypeParametre.class);
        for (TypeParametre t : TypeParametre.values()) {
            String min = props.getProperty("seuil." + t.name() + ".min");
            String max = props.getProperty("seuil." + t.name() + ".max");
            if (min != null && max != null) {
                s.put(t, new Seuil(t, Double.parseDouble(min.strip()), Double.parseDouble(max.strip())));
            }
        }
        return s;
    }
}
