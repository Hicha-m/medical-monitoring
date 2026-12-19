package com.medmon.banc;

import com.medmon.config.Configuration;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.FabriqueRepositories;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.Persistance;
import com.medmon.persistance.jdbc.FabriqueJdbc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Banc d'essai de la persistance : PostgreSQL contre SQLite, écriture directe contre écriture par lots,
 * taille des lots, taille du pool, temps de lecture de l'historique.
 * Chaque essai part d'une table vide. Résultats : tableau Markdown sur la sortie standard et
 * {@code docs/bancs/persistance.csv}.
 * <p>Usage : {@code java -cp ... com.medmon.banc.BancPersistance [config.properties]}
 * (PostgreSQL doit tourner ; SQLite écrit dans target/banc-sqlite.db).
 */
public final class BancPersistance {
    private static final Resultats RESULTATS = new Resultats("persistance",
            "essai", "sgbd", "parametre", "valeur", "mesures_par_s", "p50_ms", "p99_ms");

    public static void main(String[] args) throws Exception {
        Configuration base = Configuration.charger(args.length > 0 ? Path.of(args[0]) : null);
        String urlPg = base.texte("db.url").contains("postgresql") ? base.texte("db.url")
                : "jdbc:postgresql://localhost:5432/medmon";
        Path fichierSqlite = Path.of("target/banc-sqlite.db");

        for (String sgbd : List.of("postgresql", "sqlite")) {
            String url = sgbd.equals("postgresql") ? urlPg : "jdbc:sqlite:" + fichierSqlite;

            // D-04 / D-05 : écriture directe, une requête par mesure, N écrivains simultanés (= N appareils).
            for (int ecrivains : new int[]{1, 8, 64, 1000}) {
                try (FabriqueRepositories f = fabrique(base, sgbd, url, 8, fichierSqlite)) {
                    double debit = ecrireDirect(f.mesures(), ecrivains, sgbd.equals("sqlite") ? 5_000 : 20_000);
                    RESULTATS.ajouter("ecriture-directe", sgbd, "ecrivains", ecrivains, debit, "", "");
                }
            }
            // D-06 : taille des lots, un seul écrivain (comme EcrivainParLots).
            for (int lot : new int[]{1, 10, 100, 500, 1000, 5000}) {
                try (FabriqueRepositories f = fabrique(base, sgbd, url, 2, fichierSqlite)) {
                    double[] r = ecrireParLots(f.mesures(), lot, lot == 1 ? 5_000 : 200_000);
                    RESULTATS.ajouter("ecriture-lots", sgbd, "taille_lot", lot, r[0], r[1], r[2]);
                }
            }
            // D-01 bis : SQLite avec la même garantie de durabilité que PostgreSQL (synchronous=FULL : chaque
            // transaction validée survit à une coupure de courant).
            if (sgbd.equals("sqlite")) {
                for (int lot : new int[]{1, 500}) {
                    try (FabriqueRepositories f = fabrique(base, sgbd, url + "?synchronous=FULL", 2, fichierSqlite)) {
                        double[] r = ecrireParLots(f.mesures(), lot, lot == 1 ? 2_000 : 100_000);
                        RESULTATS.ajouter("ecriture-lots-synchronous-FULL", sgbd, "taille_lot", lot, r[0], r[1], r[2]);
                    }
                }
            }
            // D-06 bis : réécriture des lots en INSERT multi-lignes par le pilote PostgreSQL.
            if (sgbd.equals("postgresql")) {
                String avecReecriture = url + (url.contains("?") ? "&" : "?") + "reWriteBatchedInserts=true";
                try (FabriqueRepositories f = fabrique(base, sgbd, avecReecriture, 2, fichierSqlite)) {
                    double[] r = ecrireParLots(f.mesures(), 500, 200_000);
                    RESULTATS.ajouter("ecriture-lots-reWriteBatchedInserts", sgbd, "taille_lot", 500, r[0], r[1], r[2]);
                }
                // D-05 : taille du pool, écriture directe par 1000 écrivains simultanés.
                for (int pool : new int[]{1, 2, 4, 8, 16, 32, 64}) {
                    try (FabriqueRepositories f = fabrique(base, sgbd, url, pool, fichierSqlite)) {
                        double debit = ecrireDirect(f.mesures(), 1000, 20_000);
                        RESULTATS.ajouter("taille-pool", sgbd, "connexions", pool, debit, "", "");
                    }
                }
            }
            // D-01 : lecture de l'historique sur une base remplie comme après 1 h à 1000 patients (3,6 M mesures).
            try (FabriqueRepositories f = fabrique(base, sgbd, url, 4, fichierSqlite)) {
                long debut = System.nanoTime();
                Instant fin = remplir(f.mesures(), 1000, 3600);
                double secondes = (System.nanoTime() - debut) / 1e9;
                RESULTATS.ajouter("remplissage-1h-1000-patients", sgbd, "mesures", 3_600_000,
                        3_600_000 / secondes, "", "");
                for (int minutes : new int[]{10, 60}) {
                    double[] p = lireHistorique(f.mesures(), fin, minutes, 200);
                    RESULTATS.ajouter("historique", sgbd, "minutes", minutes, "", p[0], p[1]);
                }
                RESULTATS.ajouter("taille-base-1h", sgbd, "mega_octets",
                        (long) (tailleBase(f, sgbd, fichierSqlite) / 1e6), "", "", "");
            }
        }
        RESULTATS.ecrire();
    }

    private static FabriqueRepositories fabrique(Configuration base, String sgbd, String url, int pool,
                                                 Path fichierSqlite) throws Exception {
        if (sgbd.equals("sqlite")) {
            for (String suffixe : List.of("", "-wal", "-shm")) Files.deleteIfExists(Path.of(fichierSqlite + suffixe));
        }
        Properties p = base.proprietes();
        p.setProperty("db.type", sgbd);
        p.setProperty("db.url", url);
        p.setProperty("db.pool.taille", Integer.toString(pool));
        p.setProperty("db.pool.attenteMaxMs", "60000");
        FabriqueRepositories f = Persistance.creer(Configuration.depuis(p));
        f.initialiserSchema();
        if (sgbd.equals("postgresql") && f instanceof FabriqueJdbc j) {
            j.pool().avecConnexion("vider", c -> {
                try (var st = c.createStatement()) { st.execute("TRUNCATE mesure, alerte"); }
                return null;
            });
        }
        return f;
    }

    static Mesure mesure(int patient, Instant t) {
        return new Mesure("APP-" + (100 + patient), String.format("PAT-%04d", patient), Integer.toString(100 + patient),
                TypeParametre.FREQUENCE_CARDIAQUE, 60 + (patient * 7 + t.getEpochSecond()) % 50, t);
    }

    /** {@code total} mesures écrites une par une par {@code ecrivains} threads virtuels ; renvoie des mesures/s. */
    static double ecrireDirect(MesureRepository repo, int ecrivains, int total) throws Exception {
        AtomicLong restant = new AtomicLong(total);
        Instant t0 = Instant.now();
        long debut = System.nanoTime();
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> fs = new ArrayList<>();
            for (int w = 0; w < ecrivains; w++) {
                int patient = w;
                fs.add(ex.submit(() -> {
                    long i;
                    while ((i = restant.decrementAndGet()) >= 0) repo.enregistrer(mesure(patient, t0.plusMillis(i)));
                    return null;
                }));
            }
            for (Future<?> f : fs) f.get();
        }
        return total / ((System.nanoTime() - debut) / 1e9);
    }

    /** Renvoie {mesures/s, p50 ms par lot, p99 ms par lot}. */
    static double[] ecrireParLots(MesureRepository repo, int tailleLot, int total) {
        Instant t0 = Instant.now();
        int nbLots = Math.max(1, total / tailleLot);
        double[] durees = new double[nbLots];
        long debut = System.nanoTime();
        int n = 0;
        for (int l = 0; l < nbLots; l++) {
            List<Mesure> lot = new ArrayList<>(tailleLot);
            for (int i = 0; i < tailleLot; i++, n++) lot.add(mesure(n % 1000, t0.plusMillis(n)));
            long d = System.nanoTime();
            repo.enregistrerLot(lot);
            durees[l] = (System.nanoTime() - d) / 1e6;
        }
        double debit = (double) nbLots * tailleLot / ((System.nanoTime() - debut) / 1e9);
        return new double[]{debit, centile(durees, 50), centile(durees, 99)};
    }

    /** Remplit comme {@code secondes} secondes d'activité de {@code patients} patients à 1 Hz. */
    static Instant remplir(MesureRepository repo, int patients, int secondes) {
        Instant fin = Instant.now();
        List<Mesure> lot = new ArrayList<>(1000);
        for (int s = secondes; s > 0; s--) {
            Instant t = fin.minusSeconds(s);
            for (int p = 0; p < patients; p++) lot.add(mesure(p, t));
            repo.enregistrerLot(lot);
            lot.clear();
        }
        return fin;
    }

    /** Lit l'historique de {@code minutes} minutes de patients pris au hasard ; renvoie {p50, p99} en ms. */
    static double[] lireHistorique(MesureRepository repo, Instant maintenant, int minutes, int requetes) {
        java.util.Random r = new java.util.Random(42);
        double[] durees = new double[requetes];
        for (int i = 0; i < requetes; i++) {
            String patient = String.format("PAT-%04d", r.nextInt(1000));
            long d = System.nanoTime();
            List<Mesure> h = repo.historique(patient, TypeParametre.FREQUENCE_CARDIAQUE,
                    maintenant.minusSeconds(60L * minutes), maintenant);
            durees[i] = (System.nanoTime() - d) / 1e6;
            if (h.size() < minutes * 60 - 5) throw new IllegalStateException("historique incomplet : " + h.size());
        }
        return new double[]{centile(durees, 50), centile(durees, 99)};
    }

    private static long tailleBase(FabriqueRepositories f, String sgbd, Path fichierSqlite) throws Exception {
        if (sgbd.equals("sqlite")) {
            long t = 0;
            for (String s : List.of("", "-wal")) {
                Path p = Path.of(fichierSqlite + s);
                if (Files.exists(p)) t += Files.size(p);
            }
            return t;
        }
        return ((FabriqueJdbc) f).pool().avecConnexion("taille", c -> {
            try (var st = c.createStatement();
                 var rs = st.executeQuery("SELECT pg_total_relation_size('mesure')")) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    static double centile(double[] valeurs, double c) {
        double[] tri = valeurs.clone();
        Arrays.sort(tri);
        int i = (int) Math.ceil(c / 100 * tri.length) - 1;
        return tri[Math.max(0, Math.min(tri.length - 1, i))];
    }

    static String fmt(double d) { return String.format(Locale.ROOT, "%.1f", d); }
}
