package com.medmon.persistance.jdbc;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.PersistanceException;
import com.medmon.persistance.postgres.PostgresFabrique;
import com.medmon.persistance.sqlite.SqliteFabrique;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Migrations numérotées (ADR 0034), à l'identique sur PostgreSQL et SQLite : base neuve, base de chaque version livrée
 * avant la numérotation et remplie de données, erreurs, démarrages simultanés.
 */
class MigrationsTest {
    enum Sgbd { POSTGRES, SQLITE }

    private static final Path RESSOURCES = Path.of("src/main/resources/sql"), HISTORIQUE = Path.of("src/test/resources/sql-historique");
    private static final String URL = env("MEDMON_DB_URL", "jdbc:postgresql://localhost:5432/medmon");
    private static final String UTILISATEUR = env("MEDMON_DB_UTILISATEUR", "medmon"), MDP = env("MEDMON_DB_MOTDEPASSE", "medmon");
    /** Schéma PostgreSQL à part : les tables des autres tests ne sont pas touchées. */
    private static final String SCHEMA = "essai_migrations";

    @TempDir
    Path dossier;
    private final List<FabriqueJdbc> ouvertes = new ArrayList<>();
    private int numeroBase;

    private static String env(String cle, String defaut) {
        String v = System.getenv(cle);
        return v == null || v.isBlank() ? defaut : v;
    }

    // ------------------------------------------------------------------ outils

    /** Une base vide. */
    private FabriqueJdbc baseVide(Sgbd sgbd) throws SQLException {
        numeroBase++;
        if (sgbd == Sgbd.POSTGRES) {
            DriverManager.setLoginTimeout(3);
            try (Connection c = DriverManager.getConnection(URL, UTILISATEUR, MDP); Statement st = c.createStatement()) {
                st.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
                st.execute("CREATE SCHEMA " + SCHEMA);
            } catch (SQLException e) {
                assumeTrue(false, "PostgreSQL injoignable à " + URL + " : " + e.getMessage());
            }
        }
        return ouvrir(sgbd);
    }

    /** Une autre fabrique sur la même base, comme un second programme. */
    private FabriqueJdbc ouvrir(Sgbd sgbd) {
        FabriqueJdbc f = sgbd == Sgbd.POSTGRES
                ? new PostgresFabrique(URL + (URL.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA, UTILISATEUR, MDP)
                : new SqliteFabrique("jdbc:sqlite:" + dossier.resolve("base" + numeroBase + ".db"), 2, 10_000);
        ouvertes.add(f);
        return f;
    }

    @AfterEach
    void nettoyer() throws SQLException {
        boolean postgres = ouvertes.stream().anyMatch(f -> f instanceof PostgresFabrique);
        ouvertes.forEach(FabriqueJdbc::close);
        if (postgres) {
            try (Connection c = DriverManager.getConnection(URL, UTILISATEUR, MDP); Statement st = c.createStatement()) {
                st.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
            }
        }
    }

    private static void executer(FabriqueJdbc f, List<String> instructions) {
        f.pool().avecConnexion("préparer l'essai", c -> {
            try (Statement st = c.createStatement()) {
                for (String i : instructions) st.execute(i);
            }
            return null;
        });
    }

    private static List<String> lignes(FabriqueJdbc f, String requete) {
        return f.pool().avecConnexion("lire", c -> {
            List<String> r = new ArrayList<>();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(requete)) {
                int n = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 1; i <= n; i++) {
                        byte[] octets = rs.getMetaData().getColumnTypeName(i).matches("(?i)bytea|blob") ? rs.getBytes(i) : null;
                        sb.append(octets == null ? rs.getString(i) : java.util.Arrays.toString(octets)).append('|');
                    }
                    r.add(sb.toString());
                }
            }
            java.util.Collections.sort(r);
            return r;
        });
    }

    /** Colonnes de chaque table : nom → type. */
    private static Map<String, Map<String, String>> tables(FabriqueJdbc f) {
        return f.pool().avecConnexion("lire le schéma", c -> {
            Map<String, Map<String, String>> r = new TreeMap<>();
            try (ResultSet rs = c.getMetaData().getTables(null, c.getSchema(), "%", new String[]{"TABLE"})) {
                while (rs.next()) if (!rs.getString("TABLE_NAME").startsWith("sqlite_")) r.put(rs.getString("TABLE_NAME"), new TreeMap<>());
            }
            for (var t : r.entrySet()) {
                try (ResultSet rs = c.getMetaData().getColumns(null, c.getSchema(), t.getKey(), "%")) {
                    while (rs.next()) {
                        if (rs.getString("TABLE_NAME").equals(t.getKey())) t.getValue().put(rs.getString("COLUMN_NAME"), rs.getString("TYPE_NAME"));
                    }
                }
            }
            return r;
        });
    }

    /** Tables, colonnes, types et index : ce que le programme attend de la base. */
    private static TreeSet<String> structure(FabriqueJdbc f, Sgbd sgbd) {
        TreeSet<String> r = new TreeSet<>();
        tables(f).forEach((table, colonnes) -> colonnes.forEach((nom, type) -> r.add(table + "." + nom + " " + type)));
        r.addAll(lignes(f, sgbd == Sgbd.POSTGRES
                ? "SELECT indexdef FROM pg_indexes WHERE schemaname = current_schema()"
                : "SELECT name, sql FROM sqlite_master WHERE type = 'index' AND sql IS NOT NULL"));
        return r;
    }

    /** Trois lignes dans chaque table, avec une valeur plausible pour chaque type de colonne. */
    private static void remplir(FabriqueJdbc f, Sgbd sgbd) {
        List<String> ordre = new ArrayList<>(tables(f).keySet());
        ordre.sort(java.util.Comparator.comparing((String t) -> !t.equals("patient")).thenComparing(t -> t));   // clé étrangère de sejour
        for (String table : ordre) {
            Map<String, String> colonnes = tables(f).get(table);
            for (int i = 1; i <= 3; i++) {
                StringBuilder noms = new StringBuilder(), valeurs = new StringBuilder();
                for (var col : colonnes.entrySet()) {
                    if (col.getValue().endsWith("serial")) continue;   // rempli par la séquence
                    if (!noms.isEmpty()) { noms.append(", "); valeurs.append(", "); }
                    noms.append(col.getKey());
                    valeurs.append(switch (col.getValue().toLowerCase()) {
                        case "text" -> "'v" + i + "'";
                        case "timestamptz" -> "'2026-12-18T10:00:0" + i + "Z'";
                        case "date" -> "'1960-01-0" + i + "'";
                        case "bytea" -> "'\\x0" + i + "'";
                        case "blob" -> "x'0" + i + "'";
                        default -> Integer.toString(i);
                    });
                }
                executer(f, List.of("INSERT INTO " + table + " (" + noms + ") VALUES (" + valeurs + ")"));
            }
        }
    }

    private static Migrations essai(Sgbd sgbd, String... noms) {
        return new Migrations("/sql-essai/" + sgbd.name().toLowerCase() + "/migrations/", List.of(noms));
    }

    private static Dialecte dialecte(FabriqueJdbc f) { return f.dialecte(); }

    // ------------------------------------------------------------------ essais

    /** Un fichier oublié d'un côté, ou absent de la liste, ne serait jamais appliqué. */
    @ParameterizedTest
    @EnumSource(Sgbd.class)
    void laListeCorrespondAuxFichiers(Sgbd sgbd) throws Exception {
        try (Stream<Path> fichiers = Files.list(RESSOURCES.resolve(sgbd.name().toLowerCase()).resolve("migrations"))) {
            assertEquals(Migrations.LISTE.stream().map(n -> n + ".sql").toList(),
                    fichiers.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    @ParameterizedTest
    @EnumSource(Sgbd.class)
    void baseNeuvePuisRedemarrage(Sgbd sgbd) throws Exception {
        FabriqueJdbc f = baseVide(sgbd);
        f.initialiserSchema();
        List<String> avant = lignes(f, "SELECT * FROM schema_version");
        assertEquals(Migrations.LISTE.size(), avant.size());
        f.initialiserSchema();
        assertEquals(avant, lignes(f, "SELECT * FROM schema_version"), "rien n'est rejoué au redémarrage");
    }

    static Stream<Arguments> versionsLivrees() throws Exception {
        List<Arguments> r = new ArrayList<>();
        for (Sgbd s : Sgbd.values()) {
            try (Stream<Path> fichiers = Files.list(HISTORIQUE.resolve(s.name().toLowerCase()))) {
                fichiers.sorted().forEach(p -> r.add(Arguments.of(s, p.getFileName().toString())));
            }
        }
        return r.stream();
    }

    /** Le cas de la base en ligne : créée avant la numérotation, avec des données. */
    @ParameterizedTest
    @MethodSource("versionsLivrees")
    void baseExistanteCompleteeSansPerte(Sgbd sgbd, String fichier) throws Exception {
        FabriqueJdbc neuve = baseVide(sgbd);
        neuve.initialiserSchema();
        TreeSet<String> attendue = structure(neuve, sgbd);

        FabriqueJdbc f = baseVide(sgbd);
        executer(f, Migrations.instructions(Files.readString(HISTORIQUE.resolve(sgbd.name().toLowerCase()).resolve(fichier))));
        remplir(f, sgbd);
        Map<String, List<String>> avant = new TreeMap<>();
        Map<String, String> requetes = new TreeMap<>();
        tables(f).forEach((t, colonnes) -> {
            requetes.put(t, "SELECT " + String.join(", ", colonnes.keySet()) + " FROM ");
            avant.put(t, lignes(f, requetes.get(t) + t));
        });

        f.initialiserSchema();

        TreeSet<String> manque = new TreeSet<>(attendue);
        manque.removeAll(structure(f, sgbd));
        assertTrue(manque.isEmpty(), "absent de la base migrée : " + manque);
        var apres = tables(f);
        avant.forEach((t, lignesAvant) -> {
            assertEquals(3, lignesAvant.size());
            // Très ancien format des mesures : table gardée sous un autre nom (ADR 0016).
            String ou = apres.containsKey(t + "_v1") ? t + "_v1" : t;
            var lues = lignes(f, requetes.get(t) + ou);
            assertTrue(lues.containsAll(lignesAvant), t + " : " + lignesAvant + " → " + lues);
        });
        Instant t = Instant.parse("2026-12-24T10:00:00Z");
        f.mesures().enregistrer(new Mesure("APP-1", "PAT-NEUF", "101", TypeParametre.FREQUENCE_CARDIAQUE, 72, t));
        assertEquals(1, f.mesures().historique("PAT-NEUF", TypeParametre.FREQUENCE_CARDIAQUE, t, t.plusSeconds(1)).size());
    }

    @ParameterizedTest
    @EnumSource(Sgbd.class)
    void migrationSuivanteSurUneBaseRemplie(Sgbd sgbd) throws Exception {
        FabriqueJdbc f = baseVide(sgbd);
        assertEquals(1, essai(sgbd, "001_depart").appliquer(f.pool(), dialecte(f)));
        executer(f, List.of("INSERT INTO chose (nom) VALUES ('gardée')"));
        assertEquals(1, essai(sgbd, "001_depart", "002_couleur").appliquer(f.pool(), dialecte(f)));
        assertEquals(List.of("gardée|bleu|"), lignes(f, "SELECT nom, couleur FROM chose"));
        assertEquals(List.of("1|001_depart|", "2|002_couleur|"), lignes(f, "SELECT version, nom FROM schema_version"));
        assertEquals(0, essai(sgbd, "001_depart", "002_couleur").appliquer(f.pool(), dialecte(f)));
    }

    /** La 003 échoue à sa deuxième instruction : ni elle ni la 002, en attente avec elle, ne laissent de trace. */
    @ParameterizedTest
    @EnumSource(Sgbd.class)
    void uneErreurNeLaisseRienAMoitieFait(Sgbd sgbd) throws Exception {
        FabriqueJdbc f = baseVide(sgbd);
        essai(sgbd, "001_depart").appliquer(f.pool(), dialecte(f));
        var avant = structure(f, sgbd);
        var e = assertThrows(PersistanceException.class,
                () -> essai(sgbd, "001_depart", "002_couleur", "003_fautive").appliquer(f.pool(), dialecte(f)));
        assertTrue(e.getMessage().contains("003_fautive"), e.getMessage());
        assertEquals(avant, structure(f, sgbd));
        assertEquals(1, lignes(f, "SELECT version FROM schema_version").size());
        assertEquals(1, essai(sgbd, "001_depart", "002_couleur").appliquer(f.pool(), dialecte(f)), "la connexion reste utilisable");
    }

    @ParameterizedTest
    @EnumSource(Sgbd.class)
    void baseIncompatibleRefuseeSansEtreModifiee(Sgbd sgbd) throws Exception {
        FabriqueJdbc f = baseVide(sgbd);
        essai(sgbd, "001_depart", "002_couleur").appliquer(f.pool(), dialecte(f));
        var avant = structure(f, sgbd);
        assertTrue(assertThrows(PersistanceException.class, () -> essai(sgbd, "001_depart").appliquer(f.pool(), dialecte(f)))
                .getMessage().contains("version plus récente"), "programme plus ancien que la base");
        assertTrue(assertThrows(PersistanceException.class, () -> essai(sgbd, "001_depart", "002_autre").appliquer(f.pool(), dialecte(f)))
                .getMessage().contains("a changé"), "migration remplacée après coup");
        executer(f, List.of("UPDATE schema_version SET empreinte = 'x' WHERE version = 1"));
        assertTrue(assertThrows(PersistanceException.class, () -> essai(sgbd, "001_depart", "002_couleur").appliquer(f.pool(), dialecte(f)))
                .getMessage().contains("a changé"), "fichier modifié après coup");
        assertEquals(avant, structure(f, sgbd));
    }

    @ParameterizedTest
    @EnumSource(Sgbd.class)
    void demarragesEnMemeTemps(Sgbd sgbd) throws Exception {
        // La collision ne dure que quelques millisecondes : plusieurs essais, chacun sur une base neuve.
        for (int essai = 0; essai < 20; essai++) quatreDemarrages(sgbd);
    }

    private void quatreDemarrages(Sgbd sgbd) throws Exception {
        baseVide(sgbd);
        List<Callable<Void>> demarrages = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            FabriqueJdbc f = ouvrir(sgbd);
            demarrages.add(() -> { f.initialiserSchema(); return null; });
        }
        try (var ex = Executors.newFixedThreadPool(4)) {
            for (var r : ex.invokeAll(demarrages)) r.get();
        }
        assertEquals(Migrations.LISTE.size(), lignes(ouvertes.getLast(), "SELECT version FROM schema_version").size());
        ouvertes.forEach(FabriqueJdbc::close);
    }

    @org.junit.jupiter.api.Test
    void numerosVerifies() {
        assertThrows(IllegalArgumentException.class, () -> essai(Sgbd.SQLITE, "002_couleur"));
        assertThrows(IllegalArgumentException.class, () -> essai(Sgbd.SQLITE, "001_depart", "003_fautive"));
    }
}
