package com.medmon.persistance.jdbc;

import com.medmon.modele.AgregatMinute;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.persistance.BlocMesures;
import com.medmon.persistance.MesureRepository;
import com.medmon.persistance.NiveauDetail;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Mesures en JDBC pur, quel que soit le SGBD (ADR 0016, ADR 0018). Les mesures reçues attendent quelques minutes
 * dans {@code mesure} (une ligne chacune) ; chaque minute terminée est ensuite rangée dans {@code mesure_bloc}
 * (une ligne par patient, paramètre et minute, 4 octets par mesure) et résumée dans {@code mesure_minute}, puis
 * les minutes dans {@code mesure_heure}. Contextes d'alerte ({@code alerte_contexte}) et bilans de séjour
 * ({@code bilan_sejour}) sont gardés à vie. Thread-safe.
 */
final class JdbcMesureRepository implements MesureRepository {
    private static final String INSERER = "INSERT INTO mesure (horodatage, valeur, type, patient_id) VALUES (?, ?, ?, ?)";

    // Bornes incluses (BETWEEN).
    private static final String HISTORIQUE = """
            SELECT horodatage, valeur, type, patient_id
            FROM mesure
            WHERE patient_id = ? AND type = ? AND horodatage BETWEEN ? AND ?
            ORDER BY horodatage""";

    private static final String HISTORIQUE_BLOCS = """
            SELECT debut, valeurs FROM mesure_bloc
            WHERE patient_id = ? AND type = ? AND debut BETWEEN ? AND ?""";
    private static final String INSERER_BLOC = "INSERT INTO mesure_bloc (debut, type, patient_id, valeurs) VALUES (?, ?, ?, ?)";
    private static final String INSERER_MINUTE = "INSERT INTO mesure_minute (patient_id, type, minute, minimum, maximum, "
            + "moyenne, nombre) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (patient_id, type, minute) DO NOTHING";
    /** Prend (et retire) d'un coup les mesures en attente : une mesure arrivée entre-temps n'est pas perdue. */
    private static final String PRENDRE_EN_ATTENTE =
            "DELETE FROM mesure WHERE horodatage < ? RETURNING horodatage, valeur, type, patient_id";

    private static final String PURGER_AGREGATS = """
            DELETE FROM mesure_minute WHERE (patient_id, type, minute) IN
              (SELECT patient_id, type, minute FROM mesure_minute WHERE minute < ? LIMIT ?)""";
    private static final String PURGER_AGREGATS_HEURE = """
            DELETE FROM mesure_heure WHERE (patient_id, type, heure) IN
              (SELECT patient_id, type, heure FROM mesure_heure WHERE heure < ? LIMIT ?)""";
    private static final String TENDANCE = """
            SELECT patient_id, type, minute AS debut, minimum, maximum, moyenne, nombre
            FROM mesure_minute
            WHERE patient_id = ? AND type = ? AND minute BETWEEN ? AND ?
            ORDER BY minute""";
    private static final String TENDANCE_HORAIRE = """
            SELECT patient_id, type, heure AS debut, minimum, maximum, moyenne, nombre
            FROM mesure_heure
            WHERE patient_id = ? AND type = ? AND heure BETWEEN ? AND ?
            ORDER BY heure""";

    private final PoolConnexions pool;
    private final Dialecte dialecte;
    private final String agregerHeures;
    private final String purgerMesures;
    private final String purgerPartis;

    JdbcMesureRepository(PoolConnexions pool, Dialecte dialecte) {
        this.pool = pool;
        this.dialecte = dialecte;
        String heure = dialecte.debutHeure("minute");
        // Moyenne pondérée : une minute de 60 mesures compte plus qu'une minute d'une seule mesure de tension.
        this.agregerHeures = "INSERT INTO mesure_heure (patient_id, type, heure, minimum, maximum, moyenne, nombre) "
                + "SELECT patient_id, type, " + heure + ", MIN(minimum), MAX(maximum), "
                + "SUM(moyenne * nombre) / SUM(nombre), SUM(nombre) "
                + "FROM mesure_minute WHERE minute >= ? AND minute < ? "
                + "GROUP BY patient_id, type, " + heure + " "
                + "ON CONFLICT (patient_id, type, heure) DO NOTHING";
        // Purge par lots : un DELETE borné par transaction, pour ne jamais tenir longtemps de verrous ni gonfler
        // le journal de transactions pendant que les nouvelles mesures continuent d'arriver.
        String id = dialecte.identifiantLigne();
        this.purgerMesures = "DELETE FROM mesure_bloc WHERE " + id + " IN (SELECT " + id
                + " FROM mesure_bloc WHERE debut < ? LIMIT ?)";
        // Détail des patients partis depuis plus de 48 h (ou jamais admis) : supprimé, leur résumé reste.
        this.purgerPartis = "DELETE FROM mesure_bloc WHERE " + id + " IN (SELECT " + id
                + " FROM mesure_bloc WHERE debut >= ? AND debut < ? AND patient_id NOT IN"
                + " (SELECT ipp FROM sejour WHERE sortie IS NULL OR sortie >= ?) LIMIT ?)";
    }

    private void lier(PreparedStatement ps, Mesure m) throws java.sql.SQLException {
        dialecte.ecrireInstant(ps, 1, m.horodatage());
        ps.setFloat(2, (float) m.valeur());
        ps.setShort(3, m.type().code());
        ps.setString(4, m.patientId());
    }

    @Override
    public void enregistrer(Mesure m) {
        Objects.requireNonNull(m, "mesure");
        pool.avecConnexion("enregistrer une mesure", c -> {
            try (PreparedStatement ps = c.prepareStatement(INSERER)) {
                lier(ps, m);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * Un seul aller-retour pour tout le lot (batch JDBC), dans une transaction : tout ou rien.
     * Avec {@code reWriteBatchedInserts=true} dans l'URL, le pilote réécrit le lot en
     * INSERT multi-lignes (voir docs/decisions.md, D-06).
     */
    @Override
    public void enregistrerLot(List<Mesure> lot) {
        Objects.requireNonNull(lot, "lot");
        if (lot.isEmpty()) return;
        pool.avecConnexion("enregistrer un lot de " + lot.size() + " mesures", c -> {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(INSERER)) {
                for (Mesure m : lot) {
                    lier(ps, m);
                    ps.addBatch();
                }
                ps.executeBatch();
                c.commit();
            } catch (java.sql.SQLException | RuntimeException e) {
                try { c.rollback(); } catch (java.sql.SQLException ignoree) { /* connexion sans doute cassée */ }
                throw e;
            } finally {
                try { c.setAutoCommit(true); } catch (java.sql.SQLException ignoree) { /* vérifiée au retour au pool */ }
            }
            return null;
        });
    }

    /** REAL garde 7 chiffres : 37.2 revient en 37.200000762939453 ; on rend la valeur envoyée (2 décimales). */
    static double arrondi(float v) {
        return Math.round(v * 100d) / 100d;
    }

    /**
     * Mesures rangées en blocs puis mesures encore en attente, triées. L'appareil et la chambre ne sont plus
     * stockés avec chaque mesure (ils sont dans le séjour) : l'historique les rend vides. Valeurs au dixième près.
     */
    @Override
    public List<Mesure> historique(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(depuis, "depuis");
        Objects.requireNonNull(jusqua, "jusqua");
        return pool.avecConnexion("lire l'historique", c -> {
            List<Mesure> resultat = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(HISTORIQUE_BLOCS)) {
                ps.setString(1, patientId);
                ps.setShort(2, type.code());
                dialecte.ecrireInstant(ps, 3, BlocMesures.minute(depuis));
                dialecte.ecrireInstant(ps, 4, jusqua);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        for (Mesure m : BlocMesures.mesures(patientId, type, dialecte.lireInstant(rs, "debut"),
                                rs.getBytes("valeurs"))) {
                            if (!m.horodatage().isBefore(depuis) && !m.horodatage().isAfter(jusqua)) resultat.add(m);
                        }
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(HISTORIQUE)) {
                ps.setString(1, patientId);
                ps.setShort(2, type.code());
                dialecte.ecrireInstant(ps, 3, depuis);
                dialecte.ecrireInstant(ps, 4, jusqua);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        resultat.add(new Mesure("", rs.getString("patient_id"), "",
                                TypeParametre.depuisCode(rs.getInt("type")), arrondi(rs.getFloat("valeur")),
                                dialecte.lireInstant(rs, "horodatage")));
                    }
                }
            }
            resultat.sort(java.util.Comparator.comparing(Mesure::horodatage));
            return resultat;
        });
    }

    @Override
    public Instant premiereMesure() {
        return instantUnique("lire la première mesure", "SELECT MIN(horodatage) AS t FROM mesure");
    }

    @Override
    public Instant dernierAgregat() {
        return instantUnique("lire le dernier agrégat", "SELECT MAX(minute) AS t FROM mesure_minute");
    }

    @Override
    public Instant dernierAgregatHeure() {
        return instantUnique("lire le dernier agrégat horaire", "SELECT MAX(heure) AS t FROM mesure_heure");
    }

    @Override
    public Instant plusAncien(NiveauDetail niveau) {
        return instantUnique("lire la plus ancienne ligne de " + niveau.table(),
                "SELECT MIN(" + niveau.colonneTemps() + ") AS t FROM " + niveau.table());
    }

    private Instant instantUnique(String quoi, String sql) {
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                return rs.next() ? dialecte.lireInstant(rs, "t") : null;
            }
        });
    }

    /**
     * Range en blocs et résume par minute toutes les mesures en attente antérieures à {@code jusqua}, dans une seule
     * transaction (tout ou rien). {@code depuis} ne sert qu'à éviter un travail inutile : les mesures plus anciennes
     * (arrivées en retard) sont rangées aussi, dans un bloc de plus pour leur minute.
     */
    @Override
    public int agreger(Instant depuis, Instant jusqua) {
        Objects.requireNonNull(jusqua, "jusqua");
        if (depuis != null && !depuis.isBefore(jusqua)) return 0;
        return pool.avecConnexion("ranger les mesures en blocs", c -> {
            c.setAutoCommit(false);
            try {
                java.util.Map<String, List<Mesure>> parCle = new java.util.TreeMap<>();
                try (PreparedStatement ps = c.prepareStatement(PRENDRE_EN_ATTENTE)) {
                    dialecte.ecrireInstant(ps, 1, jusqua);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            Mesure m = new Mesure("", rs.getString("patient_id"), "",
                                    TypeParametre.depuisCode(rs.getInt("type")), rs.getFloat("valeur"),
                                    dialecte.lireInstant(rs, "horodatage"));
                            String cle = m.patientId() + "\u0000" + m.type().code() + "\u0000" + BlocMesures.minute(m.horodatage());
                            parCle.computeIfAbsent(cle, k -> new ArrayList<>()).add(m);
                        }
                    }
                }
                int minutes = 0;
                try (PreparedStatement bloc = c.prepareStatement(INSERER_BLOC);
                     PreparedStatement resume = c.prepareStatement(INSERER_MINUTE)) {
                    for (List<Mesure> l : parCle.values()) {
                        l.sort(java.util.Comparator.comparing(Mesure::horodatage));
                        Mesure premiere = l.getFirst();
                        Instant minute = BlocMesures.minute(premiere.horodatage());
                        List<BlocMesures.Point> points = new ArrayList<>(l.size());
                        double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY, somme = 0;
                        for (Mesure m : l) {
                            points.add(new BlocMesures.Point(m.horodatage(), m.valeur()));
                            min = Math.min(min, m.valeur());
                            max = Math.max(max, m.valeur());
                            somme += m.valeur();
                        }
                        dialecte.ecrireInstant(bloc, 1, minute);
                        bloc.setShort(2, premiere.type().code());
                        bloc.setString(3, premiere.patientId());
                        bloc.setBytes(4, BlocMesures.encoder(minute, points));
                        bloc.addBatch();
                        resume.setString(1, premiere.patientId());
                        resume.setShort(2, premiere.type().code());
                        dialecte.ecrireInstant(resume, 3, minute);
                        resume.setFloat(4, (float) min);
                        resume.setFloat(5, (float) max);
                        resume.setFloat(6, (float) (somme / l.size()));
                        resume.setShort(7, (short) Math.min(Short.MAX_VALUE, l.size()));
                        resume.addBatch();
                        minutes++;
                    }
                    if (minutes > 0) {
                        bloc.executeBatch();
                        resume.executeBatch();
                    }
                }
                c.commit();
                return minutes;
            } catch (java.sql.SQLException | RuntimeException e) {
                try { c.rollback(); } catch (java.sql.SQLException ignoree) { /* connexion sans doute cassée */ }
                throw e;
            } finally {
                try { c.setAutoCommit(true); } catch (java.sql.SQLException ignoree) { /* vérifiée au retour au pool */ }
            }
        });
    }

    @Override
    public int agregerHeures(Instant depuis, Instant jusqua) {
        return executerPlage("agréger les minutes par heure", agregerHeures, depuis, jusqua);
    }

    private int executerPlage(String quoi, String sql, Instant depuis, Instant jusqua) {
        Objects.requireNonNull(depuis, "depuis");
        Objects.requireNonNull(jusqua, "jusqua");
        if (!depuis.isBefore(jusqua)) return 0;
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                dialecte.ecrireInstant(ps, 1, depuis);
                dialecte.ecrireInstant(ps, 2, jusqua);
                return ps.executeUpdate();
            }
        });
    }

    @Override
    public int purgerMesures(Instant avant, int lotMax) {
        return purger("purger les mesures brutes", purgerMesures, avant, lotMax);
    }

    @Override
    public int purgerAgregats(Instant avant, int lotMax) {
        return purger("purger les agrégats", PURGER_AGREGATS, avant, lotMax);
    }

    @Override
    public int purgerAgregatsHeure(Instant avant, int lotMax) {
        return purger("purger les agrégats horaires", PURGER_AGREGATS_HEURE, avant, lotMax);
    }

    private int purger(String quoi, String sql, Instant avant, int lotMax) {
        Objects.requireNonNull(avant, "avant");
        if (lotMax < 1) throw new IllegalArgumentException("lotMax doit être ≥ 1");
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                dialecte.ecrireInstant(ps, 1, avant);
                ps.setInt(2, lotMax);
                return ps.executeUpdate();
            }
        });
    }

    @Override
    public long lignes(NiveauDetail niveau) {
        return entierUnique("compter les lignes de " + niveau.table(), dialecte.compterLignes(niveau.table()));
    }

    @Override
    public long octetsParLigne(NiveauDetail niveau) { return dialecte.octetsParLigne(niveau); }

    @Override
    public long octetsSurDisque() {
        String sql = dialecte.tailleSurDisque();
        return sql == null ? -1 : entierUnique("mesurer la taille des tables", sql);
    }

    private long entierUnique(String quoi, String sql) {
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("n") : 0L;
            }
        });
    }

    @Override
    public List<AgregatMinute> tendance(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        return agregats("lire la tendance", TENDANCE, patientId, type, depuis, jusqua);
    }

    @Override
    public List<AgregatMinute> tendanceHoraire(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        return agregats("lire la tendance horaire", TENDANCE_HORAIRE, patientId, type, depuis, jusqua);
    }

    private List<AgregatMinute> agregats(String quoi, String sql, String patientId, TypeParametre type,
                                         Instant depuis, Instant jusqua) {
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(type, "type");
        return pool.avecConnexion(quoi, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, patientId);
                ps.setShort(2, type.code());
                dialecte.ecrireInstant(ps, 3, depuis);
                dialecte.ecrireInstant(ps, 4, jusqua);
                List<AgregatMinute> resultat = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        resultat.add(new AgregatMinute(rs.getString("patient_id"),
                                TypeParametre.depuisCode(rs.getInt("type")), dialecte.lireInstant(rs, "debut"),
                                arrondi(rs.getFloat("minimum")), arrondi(rs.getFloat("maximum")),
                                arrondi(rs.getFloat("moyenne")), rs.getInt("nombre")));
                    }
                }
                return resultat;
            }
        });
    }

    // ------------------------------------------------------------------ long terme (ADR 0018)

    @Override
    public int purgerPartis(Instant depuis, Instant avant, Instant partiAvant, int lotMax) {
        if (!depuis.isBefore(avant)) return 0;
        return pool.avecConnexion("supprimer le détail des patients partis", c -> {
            try (PreparedStatement ps = c.prepareStatement(purgerPartis)) {
                dialecte.ecrireInstant(ps, 1, depuis);
                dialecte.ecrireInstant(ps, 2, avant);
                dialecte.ecrireInstant(ps, 3, partiAvant);
                ps.setInt(4, lotMax);
                return ps.executeUpdate();
            }
        });
    }

    private static final String ALERTES_A_CAPTURER = """
            SELECT id, patient_id, debut FROM alerte
            WHERE id > (SELECT COALESCE(MAX(alerte_id), 0) FROM alerte_contexte) AND debut < ?
            ORDER BY id LIMIT 50""";
    private static final String COPIER_CONTEXTE = """
            INSERT INTO alerte_contexte (alerte_id, debut, type, valeurs)
            SELECT ?, debut, type, valeurs FROM mesure_bloc WHERE patient_id = ? AND debut >= ? AND debut <= ?""";
    private static final String TEMOIN_CONTEXTE =
            "INSERT INTO alerte_contexte (alerte_id, debut, type, valeurs) VALUES (?, ?, 0, ?)";

    /**
     * Les alertes sont traitées dans l'ordre de leur numéro ; une ligne témoin (type 0) marque chaque alerte traitée,
     * même sans mesure autour (capteur débranché) : le prochain tour reprend après la plus grande.
     */
    @Override
    public int capturerContextes(Instant alertesAvant, java.time.Duration autour) {
        return pool.avecConnexion("garder les mesures autour des alertes", c -> {
            record A(long id, String patient, Instant debut) {}
            List<A> alertes = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(ALERTES_A_CAPTURER)) {
                dialecte.ecrireInstant(ps, 1, alertesAvant);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) alertes.add(new A(rs.getLong("id"), rs.getString("patient_id"), dialecte.lireInstant(rs, "debut")));
                }
            }
            if (alertes.isEmpty()) return 0;
            c.setAutoCommit(false);
            try (PreparedStatement copie = c.prepareStatement(COPIER_CONTEXTE);
                 PreparedStatement temoin = c.prepareStatement(TEMOIN_CONTEXTE)) {
                for (A a : alertes) {
                    copie.setLong(1, a.id());
                    copie.setString(2, a.patient());
                    dialecte.ecrireInstant(copie, 3, BlocMesures.minute(a.debut().minus(autour)));
                    dialecte.ecrireInstant(copie, 4, a.debut().plus(autour));
                    copie.executeUpdate();
                    temoin.setLong(1, a.id());
                    dialecte.ecrireInstant(temoin, 2, a.debut());
                    temoin.setBytes(3, new byte[0]);
                    temoin.executeUpdate();
                }
                c.commit();
            } catch (java.sql.SQLException | RuntimeException e) {
                try { c.rollback(); } catch (java.sql.SQLException ignoree) { /* connexion sans doute cassée */ }
                throw e;
            } finally {
                try { c.setAutoCommit(true); } catch (java.sql.SQLException ignoree) { /* vérifiée au retour au pool */ }
            }
            return alertes.size();
        });
    }

    @Override
    public List<Mesure> contexte(long alerteId) {
        return pool.avecConnexion("lire le contexte d'une alerte", c -> {
            List<Mesure> l = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT debut, type, valeurs FROM alerte_contexte WHERE alerte_id = ? AND type > 0")) {
                ps.setLong(1, alerteId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        l.addAll(BlocMesures.mesures("", TypeParametre.depuisCode(rs.getInt("type")),
                                dialecte.lireInstant(rs, "debut"), rs.getBytes("valeurs")));
                    }
                }
            }
            l.sort(java.util.Comparator.comparing(Mesure::horodatage));
            return l;
        });
    }

    @Override
    public List<String> sejoursSansBilan(Instant sortisAvant, int max) {
        return pool.avecConnexion("chercher les séjours sans bilan", c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT id FROM sejour s WHERE sortie IS NOT NULL AND sortie < ?
                      AND NOT EXISTS (SELECT 1 FROM bilan_sejour b WHERE b.sejour_id = s.id)
                    ORDER BY sortie LIMIT ?""")) {
                dialecte.ecrireInstant(ps, 1, sortisAvant);
                ps.setInt(2, max);
                List<String> l = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) l.add(rs.getString(1));
                }
                return l;
            }
        });
    }

    @Override
    public void enregistrerBilan(String sejourId, List<com.medmon.modele.BilanParametre> bilan) {
        pool.avecConnexion("enregistrer le bilan d'un séjour", c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO bilan_sejour (sejour_id, type, debut, pas_secondes, minimum, maximum, moyenne, nombre, points)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (sejour_id, type) DO NOTHING""")) {
                if (bilan.isEmpty()) {
                    ps.setString(1, sejourId);
                    ps.setShort(2, (short) 0);
                    dialecte.ecrireInstant(ps, 3, Instant.EPOCH);
                    ps.setInt(4, 1);
                    ps.setFloat(5, 0);
                    ps.setFloat(6, 0);
                    ps.setFloat(7, 0);
                    ps.setLong(8, 0);
                    ps.setBytes(9, new byte[0]);
                    ps.executeUpdate();
                    return null;
                }
                for (var b : bilan) {
                    ps.setString(1, sejourId);
                    ps.setShort(2, b.type().code());
                    dialecte.ecrireInstant(ps, 3, b.debut());
                    ps.setInt(4, b.pasSecondes());
                    ps.setFloat(5, (float) b.minimum());
                    ps.setFloat(6, (float) b.maximum());
                    ps.setFloat(7, (float) b.moyenne());
                    ps.setLong(8, b.nombre());
                    ps.setBytes(9, com.medmon.persistance.BilansSejours.encoderPoints(b.points()));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return null;
        });
    }

    @Override
    public List<com.medmon.modele.BilanParametre> bilan(String sejourId) {
        return pool.avecConnexion("lire le bilan d'un séjour", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT * FROM bilan_sejour WHERE sejour_id = ? AND type > 0 ORDER BY type")) {
                ps.setString(1, sejourId);
                List<com.medmon.modele.BilanParametre> l = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        l.add(new com.medmon.modele.BilanParametre(TypeParametre.depuisCode(rs.getInt("type")),
                                dialecte.lireInstant(rs, "debut"), rs.getInt("pas_secondes"),
                                arrondi(rs.getFloat("minimum")), arrondi(rs.getFloat("maximum")),
                                arrondi(rs.getFloat("moyenne")), rs.getLong("nombre"),
                                com.medmon.persistance.BilansSejours.decoderPoints(rs.getBytes("points"))));
                    }
                }
                return l;
            }
        });
    }
}
