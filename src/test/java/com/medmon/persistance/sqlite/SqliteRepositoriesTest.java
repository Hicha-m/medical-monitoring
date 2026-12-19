package com.medmon.persistance.sqlite;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE;
import static org.junit.jupiter.api.Assertions.*;

/** Mêmes garanties que PostgreSQL, sur un fichier SQLite temporaire (aucun serveur nécessaire). */
class SqliteRepositoriesTest {
    @TempDir
    Path dossier;

    private SqliteFabrique fabrique;
    private MesureRepository mesures;
    private AlerteRepository alertes;

    @BeforeEach
    void ouvrir() {
        fabrique = new SqliteFabrique("jdbc:sqlite:" + dossier.resolve("test.db"), 4, 10_000);
        fabrique.initialiserSchema();
        fabrique.initialiserSchema(); // idempotent
        mesures = fabrique.mesures();
        alertes = fabrique.alertes();
    }

    @AfterEach
    void fermer() { fabrique.close(); }

    private static Mesure mesure(String patient, double v, Instant t) {
        return new Mesure("APP-1", patient, "101", FREQUENCE_CARDIAQUE, v, t);
    }

    @Test
    void historiqueTrieInclutLesBornesEtFiltreParPatient() {
        Instant t = Instant.parse("2026-12-18T10:00:00.123456Z");
        mesures.enregistrer(mesure("PAT-1", 80, t.plusSeconds(2)));
        mesures.enregistrer(mesure("PAT-1", 70, t));
        mesures.enregistrer(mesure("PAT-2", 99, t.plusSeconds(1)));
        List<Mesure> h = mesures.historique("PAT-1", FREQUENCE_CARDIAQUE, t, t.plusSeconds(2));
        assertEquals(List.of(70.0, 80.0), h.stream().map(Mesure::valeur).toList());
        assertEquals(t, h.get(0).horodatage(), "précision à la microseconde conservée");
    }

    @Test
    void lotToutOuRien() {
        Instant t = Instant.now();
        List<Mesure> lot = new ArrayList<>();
        for (int i = 0; i < 1000; i++) lot.add(mesure("PAT-1", i, t.plusMillis(i)));
        mesures.enregistrerLot(lot);
        assertEquals(1000, mesures.historique("PAT-1", FREQUENCE_CARDIAQUE, t, t.plusSeconds(1)).size());
    }

    @Test
    void ecrituresConcurrentes() throws Exception {
        Instant t = Instant.now();
        try (ExecutorService ex = Executors.newFixedThreadPool(8)) {
            List<Future<?>> fs = new ArrayList<>();
            for (int w = 0; w < 8; w++) {
                String p = "PAT-" + w;
                fs.add(ex.submit(() -> { for (int i = 0; i < 50; i++) mesures.enregistrer(mesure(p, i, t.plusMillis(i))); }));
            }
            for (Future<?> f : fs) f.get();
        }
        for (int w = 0; w < 8; w++) {
            assertEquals(50, mesures.historique("PAT-" + w, FREQUENCE_CARDIAQUE, t, t.plusSeconds(1)).size());
        }
    }

    @Test
    void alertesOuvrirPuisFermer() {
        Alerte a = alertes.ouvrir(new Alerte(null, "PAT-1", "101", FREQUENCE_CARDIAQUE, NiveauAlerte.HAUTE, 130,
                Instant.parse("2026-12-18T10:00:00Z"), null));
        assertNotNull(a.id());
        assertEquals(List.of(a), alertes.actives());
        alertes.fermer(a.fermee(Instant.parse("2026-12-18T10:05:00Z")));
        assertEquals(List.of(), alertes.actives());
    }

    @Test
    void alertesRecentesGardentLeurGravite() {
        alertes.ouvrir(new Alerte(null, "PAT-1", "101", FREQUENCE_CARDIAQUE, NiveauAlerte.HAUTE,
                com.medmon.modele.Gravite.CRITIQUE, 180, Instant.now(), null));
        assertEquals(com.medmon.modele.Gravite.CRITIQUE,
                alertes.recentes(Instant.now().minusSeconds(60)).get(0).gravite());
    }

    @Test
    void acquittementUniqueEtJournalDAudit() {
        var traces = fabrique.traces();
        Alerte a = alertes.ouvrir(new Alerte(null, "PAT-1", "101", FREQUENCE_CARDIAQUE, NiveauAlerte.HAUTE,
                130, Instant.now(), null));
        assertTrue(traces.acquitter(a.id(), "ide1", Instant.now()));
        assertFalse(traces.acquitter(a.id(), "ide2", Instant.now()), "le premier acquittement fait foi");
        assertEquals("ide1", traces.acquittementsActifs().get(a.id()).par());
        alertes.fermer(a.fermee(Instant.now()));
        assertTrue(traces.acquittementsActifs().isEmpty(), "seules les alertes actives sont renvoyées");

        traces.noter(new com.medmon.modele.EntreeAudit(Instant.now(), "ide1", "CONNEXION", null, "10.0.0.1"));
        traces.noter(new com.medmon.modele.EntreeAudit(Instant.now(), "ide1", "ACQUITTEMENT", "alerte 1", "10.0.0.1"));
        assertEquals("ACQUITTEMENT", traces.audit(10).get(0).action(), "les plus récentes d'abord");
        assertEquals(2, traces.audit(10).size());
    }

    @Test
    void sejoursEtPatients() {
        com.medmon.persistance.ContratSejours.verifier(fabrique.sejours());
    }
}
