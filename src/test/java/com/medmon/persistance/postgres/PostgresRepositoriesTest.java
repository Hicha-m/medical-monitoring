package com.medmon.persistance.postgres;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;
import com.medmon.modele.NiveauAlerte;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.AlerteRepository;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.PersistanceException;
import com.medmon.persistance.jdbc.PoolConnexions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.medmon.modele.TypeParametre.FREQUENCE_CARDIAQUE;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests d'intégration sur une vraie base PostgreSQL (par défaut jdbc:postgresql://localhost:5432/medmon,
 * surchargeable par MEDMON_DB_URL / MEDMON_DB_UTILISATEUR / MEDMON_DB_MOTDEPASSE).
 * Sautés si la base n'est pas joignable. Les tables sont vidées avant chaque test.
 */
class PostgresRepositoriesTest {
    private static final String URL = env("MEDMON_DB_URL", "jdbc:postgresql://localhost:5432/medmon");
    private static final String UTILISATEUR = env("MEDMON_DB_UTILISATEUR", "medmon");
    private static final String MOT_DE_PASSE = env("MEDMON_DB_MOTDEPASSE", "medmon");

    private static final Instant T0 = Instant.parse("2026-12-18T10:00:00Z");

    private static PostgresFabrique fabrique;
    private static MesureRepository mesures;
    private static AlerteRepository alertes;

    private static String env(String cle, String defaut) {
        String v = System.getenv(cle);
        return v == null || v.isBlank() ? defaut : v;
    }

    private static Connection connexionDirecte() throws SQLException {
        return DriverManager.getConnection(URL, UTILISATEUR, MOT_DE_PASSE);
    }

    @BeforeAll
    static void demarrer() {
        DriverManager.setLoginTimeout(3);
        boolean joignable;
        try (Connection c = connexionDirecte()) {
            joignable = c.isValid(3);
        } catch (SQLException e) {
            joignable = false;
        }
        assumeTrue(joignable, "PostgreSQL injoignable à " + URL + " : tests d'intégration sautés");
        fabrique = new PostgresFabrique(URL, UTILISATEUR, MOT_DE_PASSE);
        fabrique.initialiserSchema();
        mesures = fabrique.mesures();
        alertes = fabrique.alertes();
    }

    @AfterAll
    static void arreter() {
        if (fabrique != null) fabrique.close();
    }

    @BeforeEach
    void vider() throws SQLException {
        try (Connection c = connexionDirecte(); Statement st = c.createStatement()) {
            st.execute("TRUNCATE mesure, mesure_bloc, mesure_minute, mesure_heure, alerte, alerte_contexte, bilan_sejour, mouvement, sejour, patient RESTART IDENTITY");
        }
    }

    private static Mesure mesure(String patient, double valeur, Instant quand) {
        return new Mesure("APP-" + patient, patient, "101", FREQUENCE_CARDIAQUE, valeur, quand);
    }

    /** Une mesure telle que la base la rend : le stockage compact (ADR 0016) ne garde ni l'appareil ni la chambre. */
    private static Mesure relue(String patient, double valeur, Instant quand) {
        return new Mesure("", patient, "", FREQUENCE_CARDIAQUE, valeur, quand);
    }

    // ---------- Mesures ----------

    @Test
    void conservationResumeParMinuteEtPurgeParLots() {
        List<Mesure> lot = new ArrayList<>();
        for (int s = 0; s < 600; s++) lot.add(mesure("PAT-1", 60 + (s % 60), T0.plusSeconds(s)));
        mesures.enregistrerLot(lot);
        var c = new com.medmon.persistance.Conservation(mesures,
                new com.medmon.persistance.Conservation.Regles(java.time.Duration.ofHours(1), java.time.Duration.ZERO, 100),
                java.time.Clock.fixed(T0.plus(java.time.Duration.ofMinutes(65)), java.time.ZoneOffset.UTC));

        var bilan = c.executerUnTour();

        assertEquals(10, bilan.agregatsCrees());
        assertEquals(5, bilan.mesuresSupprimees(), "les 5 premières minutes (5 blocs) ont plus d'une heure");
        var t = mesures.tendance("PAT-1", FREQUENCE_CARDIAQUE, T0, T0.plus(java.time.Duration.ofHours(1)));
        assertEquals(10, t.size());
        assertEquals(T0, t.getFirst().minute());
        assertEquals(60, t.getFirst().minimum());
        assertEquals(119, t.getFirst().maximum());
        assertEquals(60, t.getFirst().nombre());
        assertEquals(T0.plus(java.time.Duration.ofMinutes(9)), mesures.dernierAgregat());
    }

    @Test
    void initialiserSchemaEstIdempotent() {
        assertDoesNotThrow(() -> fabrique.initialiserSchema());
    }

    @Test
    void historiqueRelitLesMesuresTrieesParHorodatage() {
        // insérées dans le désordre
        mesures.enregistrer(mesure("PAT-001", 80, T0.plusSeconds(2)));
        mesures.enregistrer(mesure("PAT-001", 70, T0));
        mesures.enregistrer(mesure("PAT-001", 75.5, T0.plusSeconds(1)));

        List<Mesure> h = mesures.historique("PAT-001", FREQUENCE_CARDIAQUE, T0, T0.plusSeconds(10));

        assertEquals(List.of(
                relue("PAT-001", 70, T0),
                relue("PAT-001", 75.5, T0.plusSeconds(1)),
                relue("PAT-001", 80, T0.plusSeconds(2))), h);
    }

    @Test
    void historiqueIncluLesBornes() {
        mesures.enregistrer(mesure("PAT-001", 1, T0.minusMillis(1)));   // juste avant
        mesures.enregistrer(mesure("PAT-001", 2, T0));                  // borne basse
        mesures.enregistrer(mesure("PAT-001", 3, T0.plusSeconds(5)));   // milieu
        mesures.enregistrer(mesure("PAT-001", 4, T0.plusSeconds(10)));  // borne haute
        mesures.enregistrer(mesure("PAT-001", 5, T0.plusSeconds(10).plusMillis(1))); // juste après

        List<Double> valeurs = mesures.historique("PAT-001", FREQUENCE_CARDIAQUE, T0, T0.plusSeconds(10))
                .stream().map(Mesure::valeur).toList();

        assertEquals(List.of(2.0, 3.0, 4.0), valeurs);
    }

    @Test
    void historiqueFiltreParPatient() {
        mesures.enregistrer(mesure("PAT-001", 70, T0));
        mesures.enregistrer(mesure("PAT-002", 90, T0));

        List<Mesure> h = mesures.historique("PAT-002", FREQUENCE_CARDIAQUE, T0, T0);

        assertEquals(List.of(relue("PAT-002", 90, T0)), h);
        assertTrue(mesures.historique("PAT-003", FREQUENCE_CARDIAQUE, T0, T0).isEmpty());
    }

    @Test
    void historiqueFiltreParType() throws SQLException {
        mesures.enregistrer(mesure("PAT-001", 70, T0));
        // Une mesure d'un autre type, écrite directement en SQL (le type est un code numérique).
        try (Connection c = connexionDirecte(); Statement st = c.createStatement()) {
            st.executeUpdate("INSERT INTO mesure (horodatage, valeur, type, patient_id) VALUES ('2026-12-18T10:00:00Z', 38.5, "
                    + com.medmon.modele.TypeParametre.TEMPERATURE.code() + ", 'PAT-001')");
        }

        List<Mesure> h = mesures.historique("PAT-001", FREQUENCE_CARDIAQUE, T0, T0);

        assertEquals(List.of(relue("PAT-001", 70, T0)), h);
    }

    @Test
    void horodatageStockeEnUtcIndependammentDuFuseau() throws SQLException {
        Instant precis = Instant.parse("2026-06-30T23:59:59.123Z"); // heure d'été à Paris, veille de changement de jour
        mesures.enregistrer(mesure("PAT-001", 70, precis));

        try (Connection c = connexionDirecte(); Statement st = c.createStatement()) {
            st.execute("SET TIME ZONE 'Pacific/Auckland'");
            try (ResultSet rs = st.executeQuery(
                    "SELECT (extract(epoch FROM horodatage) * 1000)::bigint FROM mesure")) {
                assertTrue(rs.next());
                assertEquals(precis.toEpochMilli(), rs.getLong(1));
            }
        }
        assertEquals(precis, mesures.historique("PAT-001", FREQUENCE_CARDIAQUE, precis, precis).get(0).horodatage());
    }

    @Test
    void ecrituresConcurrentesDepuisPlusieursThreads() throws Exception {
        int appareils = 16;   // plus de threads que de connexions dans le pool (8)
        int parAppareil = 50;
        ExecutorService executeur = Executors.newFixedThreadPool(appareils);
        CountDownLatch depart = new CountDownLatch(1);
        try {
            List<Future<?>> taches = new ArrayList<>();
            for (int a = 0; a < appareils; a++) {
                String patient = "PAT-" + a;
                taches.add(executeur.submit((Callable<Void>) () -> {
                    depart.await();
                    for (int i = 0; i < parAppareil; i++) {
                        mesures.enregistrer(mesure(patient, 60 + i, T0.plusMillis(i)));
                    }
                    return null;
                }));
            }
            depart.countDown();
            for (Future<?> t : taches) t.get(60, TimeUnit.SECONDS);
        } finally {
            executeur.shutdownNow();
        }

        for (int a = 0; a < appareils; a++) {
            List<Mesure> h = mesures.historique("PAT-" + a, FREQUENCE_CARDIAQUE, T0, T0.plusSeconds(1));
            assertEquals(parAppareil, h.size(), "PAT-" + a);
            for (int i = 0; i < parAppareil; i++) {
                assertEquals(60 + i, h.get(i).valeur());
                assertEquals(T0.plusMillis(i), h.get(i).horodatage());
            }
        }
    }

    // ---------- Alertes ----------

    private static Alerte alerte(String patient, NiveauAlerte niveau, double valeur, Instant debut) {
        return new Alerte(null, patient, "101", FREQUENCE_CARDIAQUE, niveau, valeur, debut, null);
    }

    @Test
    void ouvrirAttribueUnIdEtApparaitDansActives() {
        Alerte ouverte = alertes.ouvrir(alerte("PAT-001", NiveauAlerte.HAUTE, 130, T0));

        assertNotNull(ouverte.id());
        assertTrue(ouverte.estActive());
        assertEquals(List.of(ouverte), alertes.actives());
    }

    @Test
    void fermerRetireDesActivesEtEnregistreLaFin() throws SQLException {
        Alerte a1 = alertes.ouvrir(alerte("PAT-001", NiveauAlerte.HAUTE, 130, T0));
        Alerte a2 = alertes.ouvrir(alerte("PAT-002", NiveauAlerte.BASSE, 45, T0.plusSeconds(1)));
        assertNotEquals(a1.id(), a2.id());

        Instant fin = T0.plusSeconds(30);
        alertes.fermer(a1.fermee(fin));

        assertEquals(List.of(a2), alertes.actives());
        try (Connection c = connexionDirecte(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT fin FROM alerte WHERE id = " + a1.id())) {
            assertTrue(rs.next());
            assertEquals(fin, rs.getObject(1, java.time.OffsetDateTime.class).toInstant());
        }
    }

    @Test
    void activesTrieesParDebut() {
        Alerte tardive = alertes.ouvrir(alerte("PAT-001", NiveauAlerte.HAUTE, 130, T0.plusSeconds(5)));
        Alerte precoce = alertes.ouvrir(alerte("PAT-002", NiveauAlerte.BASSE, 45, T0));

        assertEquals(List.of(precoce, tardive), alertes.actives());
    }

    @Test
    void fermerRefuseUneAlerteInvalide() {
        Alerte nonEnregistree = alerte("PAT-001", NiveauAlerte.HAUTE, 130, T0);
        assertThrows(IllegalArgumentException.class, () -> alertes.fermer(nonEnregistree.fermee(T0)));

        Alerte ouverte = alertes.ouvrir(nonEnregistree);
        assertThrows(IllegalArgumentException.class, () -> alertes.fermer(ouverte)); // fin null

        assertThrows(PersistanceException.class, () -> alertes.fermer(ouverte.avecId(999_999).fermee(T0)));
    }

    @Test
    void lePoolSurvitAUneErreurSql() {
        // Pool d'une seule connexion : si une erreur SQL la perdait ou ne la rendait pas, l'appel suivant bloquerait.
        try (PoolConnexions pool = new PoolConnexions(URL, UTILISATEUR, MOT_DE_PASSE, 1, 2_000)) {
            for (int i = 0; i < 5; i++) {
                assertThrows(PersistanceException.class, () -> pool.avecConnexion("requête fausse", c -> {
                    try (Statement st = c.createStatement()) {
                        return st.executeQuery("SELECT * FROM table_inexistante");
                    }
                }));
            }
            int un = pool.avecConnexion("requête correcte", c -> {
                try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT 1")) {
                    rs.next();
                    return rs.getInt(1);
                }
            });
            assertEquals(1, un);
        }
    }

    @Test
    void sejoursEtPatients() {
        com.medmon.persistance.ContratSejours.verifier(fabrique.sejours());
    }

    @Test
    void longTermeBlocsContextesPartisEtBilans() {
        List<Mesure> lot = new ArrayList<>();
        for (int s = 0; s < 20 * 60; s++) lot.add(mesure("PAT-LT", 60 + (s % 60), T0.plusSeconds(s).plusMillis(250)));
        mesures.enregistrerLot(lot);
        Alerte a = alertes.ouvrir(alerte("PAT-LT", NiveauAlerte.HAUTE, 130, T0.plus(java.time.Duration.ofMinutes(8))));
        var c = new com.medmon.persistance.Conservation(mesures, new com.medmon.persistance.Conservation.Regles(
                java.time.Duration.ZERO, java.time.Duration.ZERO, 1000, 0, 0, java.time.Duration.ofHours(48)),
                java.time.Clock.fixed(T0.plus(java.time.Duration.ofMinutes(25)), java.time.ZoneOffset.UTC));
        c.executerUnTour();

        List<Mesure> h = mesures.historique("PAT-LT", FREQUENCE_CARDIAQUE, T0, T0.plus(java.time.Duration.ofMinutes(20)));
        assertEquals(1200, h.size());
        assertEquals(T0.plusMillis(300), h.getFirst().horodatage(), "au dixième de seconde");
        assertEquals(1, c.totalContextes());
        assertEquals(600, mesures.contexte(a.id()).stream().filter(m ->
                !m.horodatage().isBefore(a.debut().minusSeconds(300)) && !m.horodatage().isAfter(a.debut().plusSeconds(300))).count());
        assertEquals(0, c.totalPartisSupprimes(), "moins de 48 h : rien");
        var plusTard = new com.medmon.persistance.Conservation(mesures, c.regles(),
                java.time.Clock.fixed(T0.plus(java.time.Duration.ofHours(50)), java.time.ZoneOffset.UTC));
        plusTard.executerUnTour();
        assertEquals(20, plusTard.totalPartisSupprimes(), "PAT-LT n'a jamais été admis : compté comme parti");
        assertTrue(mesures.historique("PAT-LT", FREQUENCE_CARDIAQUE, T0, T0.plus(java.time.Duration.ofHours(1))).isEmpty());
        assertFalse(mesures.contexte(a.id()).isEmpty(), "le contexte de l'alerte reste");

        mesures.enregistrerBilan("S-PG", List.of(new com.medmon.modele.BilanParametre(FREQUENCE_CARDIAQUE, T0, 60, 60, 119,
                89.5, 1200, java.util.Arrays.asList(new com.medmon.modele.BilanParametre.Point(60, 119, 89.5), null))));
        mesures.enregistrerBilan("S-PG", List.of());   // rejoué : sans effet
        var b = mesures.bilan("S-PG");
        assertEquals(1, b.size());
        assertNull(b.getFirst().points().get(1));
    }

    @Test
    void identitesChiffreesEtRevocations() throws Exception {
        // Schéma à part : ne touche pas aux patients du poste de développement.
        String url = URL + (URL.contains("?") ? "&" : "?") + "currentSchema=essai_chiffrement";
        try (Connection c = connexionDirecte(); Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS essai_chiffrement CASCADE");
            st.execute("CREATE SCHEMA essai_chiffrement");
        }
        try {
            com.medmon.persistance.ContratChiffrement.verifier(() -> new PostgresFabrique(url, UTILISATEUR, MOT_DE_PASSE),
                    () -> DriverManager.getConnection(url, UTILISATEUR, MOT_DE_PASSE));
        } finally {
            try (Connection c = connexionDirecte(); Statement st = c.createStatement()) {
                st.execute("DROP SCHEMA IF EXISTS essai_chiffrement CASCADE");
            }
        }
    }
}
