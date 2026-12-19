package com.medmon.simulateur.regie;

import com.medmon.simulateur.scenario.LangageScenario;
import com.medmon.simulateur.scenario.Scenario;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Bibliothèque des scénarios prêts à l'emploi : ceux livrés avec le programme ({@code /scenarios/*.scn}, dans
 * l'ordre de {@code /scenarios/catalogue.txt}), puis ceux d'un dossier externe ({@code simulateur.regie.scenarios})
 * pour en ajouter sans recompiler. Un fichier invalide est signalé au démarrage et ignoré.
 */
public final class CatalogueScenarios {
    private static final Logger JOURNAL = Logger.getLogger(CatalogueScenarios.class.getName());
    private static final String RACINE = "/scenarios/";

    private final Map<String, Scenario> scenarios = new LinkedHashMap<>();

    public CatalogueScenarios(Path dossierExterne) {
        for (String nom : lignes(RACINE + "catalogue.txt")) {
            try (InputStream in = CatalogueScenarios.class.getResourceAsStream(RACINE + nom + ".scn")) {
                if (in == null) {
                    JOURNAL.warning(() -> "scénario du catalogue introuvable : " + nom);
                    continue;
                }
                ajouter(nom, new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                JOURNAL.warning(() -> "scénario illisible : " + nom + " (" + e.getMessage() + ")");
            }
        }
        if (dossierExterne != null && Files.isDirectory(dossierExterne)) {
            try (Stream<Path> fichiers = Files.list(dossierExterne)) {
                for (Path f : fichiers.filter(p -> p.toString().endsWith(".scn")).sorted().toList()) {
                    String nom = f.getFileName().toString().replaceFirst("\\.scn$", "");
                    ajouter(nom, Files.readString(f, StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                JOURNAL.warning(() -> "dossier de scénarios illisible : " + dossierExterne + " (" + e.getMessage() + ")");
            }
        }
    }

    private void ajouter(String nom, String texte) {
        try {
            scenarios.put(nom, LangageScenario.lire(nom, texte));
        } catch (LangageScenario.ErreurScenario e) {
            JOURNAL.warning(() -> "scénario « " + nom + " » ignoré :\n  " + String.join("\n  ", e.erreurs()));
        }
    }

    public List<Scenario> tous() { return new ArrayList<>(scenarios.values()); }

    public Optional<Scenario> trouver(String id) { return Optional.ofNullable(scenarios.get(id)); }

    private static List<String> lignes(String ressource) {
        try (InputStream in = CatalogueScenarios.class.getResourceAsStream(ressource)) {
            if (in == null) return List.of();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
        } catch (IOException e) {
            return List.of();
        }
    }
}
