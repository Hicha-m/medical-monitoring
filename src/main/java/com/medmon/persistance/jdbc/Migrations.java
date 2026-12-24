package com.medmon.persistance.jdbc;

import com.medmon.persistance.PersistanceException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Migrations numérotées du schéma (ADR 0034). Chaque changement est un fichier {@code NNN_nom.sql}, un par SGBD, appliqué
 * une seule fois et dans l'ordre. La table {@code schema_version} de la base dit lesquels l'ont été.
 * <ul>
 *   <li><b>Tout ou rien</b> : les migrations en attente passent dans une seule transaction. En cas d'erreur, la base
 *       reste exactement comme avant et le programme ne démarre pas.</li>
 *   <li><b>Un seul à la fois</b> : deux programmes lancés ensemble ne migrent pas deux fois ({@link Dialecte#commencerMigration}).</li>
 *   <li><b>Une migration appliquée ne change plus</b> : son empreinte est vérifiée à chaque démarrage (commentaires et mise en page exclus).</li>
 *   <li><b>Pas de retour en arrière</b> : une base plus récente que le programme est refusée, sans être modifiée.</li>
 * </ul>
 */
final class Migrations {
    /** Fichiers à appliquer, dans l'ordre. Ajouter une ligne ici et le fichier dans les dossiers des deux SGBD. */
    static final List<String> LISTE = List.of("001_socle");

    private static final System.Logger JOURNAL = System.getLogger(Migrations.class.getName());

    private record Migration(int version, String nom, List<String> instructions, String empreinte) {}

    private record Appliquee(String nom, String empreinte) {}

    private final List<Migration> migrations = new ArrayList<>();

    Migrations(String dossier, List<String> noms) {
        for (String nom : noms) {
            int version = migrations.size() + 1;
            if (!nom.matches("\\d{3}_[a-z0-9_]+") || Integer.parseInt(nom.substring(0, 3)) != version) {
                throw new IllegalArgumentException("migration mal numérotée : " + nom + " (numéro attendu : " + version + ")");
            }
            List<String> instructions = instructions(lire(dossier + nom + ".sql"));
            migrations.add(new Migration(version, nom, instructions, empreinte(instructions)));
        }
    }

    /** Applique ce qui manque. @return le nombre de migrations appliquées */
    int appliquer(PoolConnexions pool, Dialecte dialecte) {
        return pool.avecConnexion("mettre à jour le schéma de la base", c -> {
            boolean fini = false;
            try {
                dialecte.commencerMigration(c);
                int n = appliquer(c, dialecte);
                c.commit();
                fini = true;
                return n;
            } finally {
                if (!fini) annuler(c);
                dialecte.finirMigration(c);
            }
        });
    }

    private static void annuler(Connection c) {
        try {
            c.rollback();
        } catch (SQLException e) {
            // Connexion perdue : la base annule d'elle-même. L'erreur d'origine reste celle qui remonte.
            JOURNAL.log(System.Logger.Level.WARNING, "annulation de la migration impossible", e);
        }
    }

    private int appliquer(Connection c, Dialecte dialecte) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY, nom TEXT NOT NULL, "
                    + "empreinte TEXT NOT NULL, appliquee_le " + dialecte.typeInstant() + " NOT NULL)");
        }
        Map<Integer, Appliquee> faites = lireAppliquees(c);
        verifier(faites);
        int n = 0;
        for (Migration m : migrations) {
            if (faites.containsKey(m.version())) continue;
            executer(c, m);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO schema_version (version, nom, empreinte, appliquee_le) VALUES (?, ?, ?, ?)")) {
                ps.setInt(1, m.version());
                ps.setString(2, m.nom());
                ps.setString(3, m.empreinte());
                dialecte.ecrireInstant(ps, 4, Instant.now());
                ps.executeUpdate();
            }
            JOURNAL.log(System.Logger.Level.INFO, "Schéma de la base : migration " + m.nom() + " appliquée");
            n++;
        }
        return n;
    }

    private static Map<Integer, Appliquee> lireAppliquees(Connection c) throws SQLException {
        Map<Integer, Appliquee> r = new TreeMap<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT version, nom, empreinte FROM schema_version")) {
            while (rs.next()) r.put(rs.getInt("version"), new Appliquee(rs.getString("nom"), rs.getString("empreinte")));
        }
        return r;
    }

    private void verifier(Map<Integer, Appliquee> faites) {
        int rang = 0;
        for (var e : faites.entrySet()) {
            int version = e.getKey();
            if (version > migrations.size()) {
                throw new PersistanceException("la base est à la version " + version + " (" + e.getValue().nom()
                        + "), ce programme ne connaît que jusqu'à la version " + migrations.size()
                        + " : lancer une version plus récente, ou restaurer une sauvegarde d'avant la mise à jour");
            }
            if (version != ++rang) throw new PersistanceException("migration " + rang + " absente de la base alors que la " + version + " y est");
            Migration m = migrations.get(version - 1);
            if (!m.nom().equals(e.getValue().nom()) || !m.empreinte().equals(e.getValue().empreinte())) {
                throw new PersistanceException("la migration " + m.nom() + " a changé depuis son application à cette base ("
                        + e.getValue().nom() + ") : remettre le fichier d'origine et écrire le changement dans une nouvelle migration");
            }
        }
    }

    private static void executer(Connection c, Migration m) throws SQLException {
        boolean socle = m.version() == 1;
        if (socle) migrerFormatCompact(c);
        try (Statement st = c.createStatement()) {
            for (String instruction : m.instructions()) {
                try {
                    st.execute(instruction);
                } catch (SQLException e) {
                    // Base d'avant la numérotation : SQLite n'a pas « ADD COLUMN IF NOT EXISTS ».
                    boolean dejaFaite = socle && instruction.startsWith("ALTER TABLE")
                            && String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).contains("duplicate column");
                    if (!dejaFaite) throw new SQLException("migration " + m.nom() + " : " + e.getMessage(), e.getSQLState(), e);
                }
            }
        }
    }

    /**
     * Bases créées avant le format compact (ADR 0016) : les tables {@code mesure} et {@code mesure_minute} avaient une
     * colonne {@code chambre}. Elles sont renommées en {@code *_v1} (rien n'est supprimé) et le script recrée les
     * nouvelles. Les anciennes se suppriment à la main une fois vérifiées : {@code DROP TABLE mesure_v1}.
     */
    static void migrerFormatCompact(Connection c) throws SQLException {
        for (String table : new String[]{"mesure", "mesure_minute"}) {
            boolean ancienFormat;
            try (ResultSet rs = c.getMetaData().getColumns(null, c.getSchema(), table, "chambre")) {
                ancienFormat = rs.next();
            }
            if (!ancienFormat) continue;
            try (Statement st = c.createStatement()) {
                st.execute("ALTER TABLE " + table + " RENAME TO " + table + "_v1");
                if (c.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT).contains("postgres")
                        && table.equals("mesure_minute")) {
                    // Le nom de la clé primaire resterait pris par l'ancienne table.
                    st.execute("ALTER TABLE mesure_minute_v1 RENAME CONSTRAINT mesure_minute_pkey TO mesure_minute_v1_pkey");
                }
            }
            JOURNAL.log(System.Logger.Level.WARNING,
                    "Ancien format de la table " + table + " : renommée en " + table + "_v1 (données conservées, "
                            + "à supprimer avec DROP TABLE " + table + "_v1 une fois vérifiées)");
        }
    }

    /** Découpe un script SQL simple (sans ';' dans les chaînes) et retire les commentaires « -- ». */
    static List<String> instructions(String script) {
        StringBuilder sansCommentaires = new StringBuilder();
        for (String ligne : script.split("\n")) {
            int i = ligne.indexOf("--");
            sansCommentaires.append(i >= 0 ? ligne.substring(0, i) : ligne).append('\n');
        }
        List<String> resultat = new ArrayList<>();
        for (String s : sansCommentaires.toString().split(";")) {
            if (!s.isBlank()) resultat.add(s.strip());
        }
        return resultat;
    }

    private static String lire(String chemin) {
        try (InputStream in = Migrations.class.getResourceAsStream(chemin)) {
            if (in == null) throw new PersistanceException("script introuvable dans le classpath : " + chemin);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new PersistanceException("script illisible : " + chemin, e);
        }
    }

    private static String empreinte(List<String> instructions) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(String.join(";", instructions).replaceAll("\\s+", " ").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // SHA-256 est présent dans toute JVM
        }
    }
}
