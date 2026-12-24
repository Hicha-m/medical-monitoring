package com.medmon.simulateur;

import com.medmon.config.Configuration;
import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.CodecAdmission;
import com.medmon.patients.MotifSortie;
import com.medmon.patients.Pathologie;
import com.medmon.patients.Patient;
import com.medmon.patients.Sejour;
import com.medmon.protocole.CodecMessage;
import com.medmon.reception.ContexteTls;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * Rejoue le jeu de données de référence des consignes ({@code reference-v1/}) vers un poste en marche, comme de vrais
 * moniteurs : une connexion TLS mutuelle par moniteur, plus celle du SIH pour les admissions, transferts et sorties.
 * Contrairement au {@link Simulateur}, rien n'est tiré au hasard : les valeurs, leur ordre et leurs écarts viennent des
 * fichiers. Seule la date de départ change. Scénarios et résultats attendus : docs/jeu-de-reference.md.
 *
 * <p>Usage : {@code java -cp ... com.medmon.simulateur.RejeuReference <config.properties> <vitesse> <scénario>...}
 */
public final class RejeuReference {
    public static final List<String> SCENARIOS = List.of("REF-REA-6", "LOAD-16", "MAP-01", "TECH-01");
    private static final int DUREE_SECONDES = 60;
    /** Le poste traite chaque connexion à part : laisser les admissions passer avant les mesures, et les mesures avant les sorties. */
    private static final Duration PAUSE = Duration.ofSeconds(1);
    private static final Map<String, TypeParametre> PARAMETRES = Map.of(
            "heart-rate", TypeParametre.FREQUENCE_CARDIAQUE,
            "spo2", TypeParametre.SATURATION_OXYGENE,
            "blood-pressure-systolic", TypeParametre.PRESSION_SYSTOLIQUE,
            "blood-pressure-diastolic", TypeParametre.PRESSION_DIASTOLIQUE,
            "respiratory-rate", TypeParametre.FREQUENCE_RESPIRATOIRE);

    /** Une ligne d'un fichier de mesures. */
    public record Observation(int seconde, String patient, String appareil, String unite, String chambre, String lit,
                              TypeParametre type, double valeur) {}

    /** Ce qui a été envoyé. @param sejours numéros des séjours créés pour ce passage */
    public record Bilan(String scenario, Instant depart, int envoyees, int nonEnvoyees, List<String> sejours) {}

    private final Path dossier;
    private final Function<String, SSLContext> contextes;
    private final String hote;
    private final int port;
    private final int vitesse;

    /** @param vitesse 1 (temps réel), 2 ou 4 ; au-delà, un moniteur dépasserait les 20 mesures par seconde admises par le poste */
    public RejeuReference(Path dossier, Function<String, SSLContext> contextes, String hote, int port, int vitesse) {
        if (vitesse != 1 && vitesse != 2 && vitesse != 4) throw new IllegalArgumentException("vitesse : 1, 2 ou 4");
        this.dossier = dossier;
        this.contextes = contextes;
        this.hote = hote;
        this.port = port;
        this.vitesse = vitesse;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage : RejeuReference <config.properties> <vitesse : 1, 2 ou 4> <scénario>...  parmi " + SCENARIOS);
            System.exit(2);
        }
        Configuration config = Configuration.charger(Path.of(args[0]));
        var rejeu = new RejeuReference(Path.of("reference-v1"), Simulateur.contextesAppareils(config),
                config.texte("simulateur.hote"), config.entier("reception.port"), Integer.parseInt(args[1]));
        for (String scenario : List.of(args).subList(2, args.length)) {
            System.out.println(scenario + " : départ");
            Bilan b = rejeu.rejouer(scenario);
            System.out.println(scenario + " : " + b.envoyees() + " mesures envoyées, " + b.nonEnvoyees()
                    + " perdues pendant les coupures, " + b.sejours().size() + " séjour(s)");
        }
    }

    /** Rejoue un scénario en entier ; rend la main quand les patients sont sortis. */
    public Bilan rejouer(String scenario) throws IOException, InterruptedException {
        return switch (scenario) {
            case "REF-REA-6" -> mesures(scenario, "rea_6beds_measurements.csv", Map.of());
            case "LOAD-16" -> mesures(scenario, "load_16_monitor_measurements.csv", Map.of());
            case "TECH-01" -> mesures(scenario, "rea_6beds_measurements.csv", evenements());
            case "MAP-01" -> parcours();
            default -> throw new IllegalArgumentException("scénario inconnu : " + scenario + " (connus : " + SCENARIOS + ")");
        };
    }

    // ------------------------------------------------------------------ mesures et coupures

    private Bilan mesures(String scenario, String fichier, Map<Integer, List<Map<String, String>>> evenements)
            throws IOException, InterruptedException {
        Map<Integer, Map<String, List<Observation>>> parSeconde = new TreeMap<>();
        Map<String, Observation> moniteurs = new LinkedHashMap<>();
        for (Observation o : observations(fichier)) {
            parSeconde.computeIfAbsent(o.seconde(), s -> new LinkedHashMap<>()).computeIfAbsent(o.appareil(), a -> new ArrayList<>()).add(o);
            moniteurs.putIfAbsent(o.appareil(), o);
        }
        Map<String, SSLSocket> liaisons = new HashMap<>();
        List<Sejour> sejours = new ArrayList<>();
        String passage = Long.toString(System.currentTimeMillis(), 36).toUpperCase();
        int envoyees = 0, perdues = 0;
        try (SSLSocket sih = connecter("SIH")) {
            for (Observation o : moniteurs.values()) {
                Sejour s = new Sejour("REF" + passage + "-" + (sejours.size() + 1), patient(o.patient()), o.unite(), o.chambre(), o.lit(),
                        o.appareil(), Pathologie.AUTRE.name(), "Rejeu " + scenario + ", données synthétiques", null, null,
                        maintenant(), null, null, null);
                sejours.add(s);
                envoyer(sih, CodecAdmission.admission(s));
                liaisons.put(o.appareil(), connecter(o.appareil()));
            }
            Thread.sleep(PAUSE);
            Instant depart = maintenant();
            boolean centraleJoignable = true;
            java.util.Set<String> coupes = new java.util.HashSet<>();
            for (var seconde : parSeconde.entrySet()) {
                Instant heure = depart.plusMillis(seconde.getKey() * 1000L / vitesse);
                attendre(sih, heure);
                for (Map<String, String> e : evenements.getOrDefault(seconde.getKey(), List.of())) {
                    switch (e.get("event_type")) {
                        case "connected" -> { }   // déjà fait au départ
                        case "device_connection_lost" -> coupes.add(moniteur(e.get("scope_id"), moniteurs));
                        case "device_connection_restored" -> coupes.remove(moniteur(e.get("scope_id"), moniteurs));
                        case "central_link_lost" -> centraleJoignable = false;
                        case "central_link_restored" -> centraleJoignable = true;
                        default -> throw new IOException("événement inconnu : " + e.get("event_type"));
                    }
                }
                for (var envoi : seconde.getValue().entrySet()) {
                    String appareil = envoi.getKey();
                    if (!centraleJoignable || coupes.contains(appareil)) {
                        SSLSocket s = liaisons.remove(appareil);
                        if (s != null) s.close();
                        perdues += envoi.getValue().size();   // le moniteur n'a pas de mémoire : rien n'est renvoyé après
                        continue;
                    }
                    SSLSocket s = liaisons.get(appareil);
                    if (s == null) liaisons.put(appareil, s = connecter(appareil));
                    StringBuilder lot = new StringBuilder();
                    for (Observation o : envoi.getValue()) {
                        if (!lot.isEmpty()) lot.append('\n');
                        lot.append(CodecMessage.encoder(new Mesure(appareil, o.patient(), o.chambre(), o.type(), o.valeur(), heure)));
                    }
                    envoyer(s, lot.toString());
                    envoyees += envoi.getValue().size();
                }
            }
            Thread.sleep(PAUSE);
            for (Sejour s : sejours) envoyer(sih, CodecAdmission.sortie(s.id(), MotifSortie.RETOUR_DOMICILE, maintenant()));
            return new Bilan(scenario, depart, envoyees, perdues, sejours.stream().map(Sejour::id).toList());
        } finally {
            for (SSLSocket s : liaisons.values()) {
                try { s.close(); } catch (IOException ignoree) { /* fermeture best effort */ }
            }
        }
    }

    public List<Observation> observations(String fichier) throws IOException {
        List<Observation> r = new ArrayList<>();
        for (Map<String, String> l : csv(dossier.resolve("synthetic").resolve(fichier))) {
            TypeParametre type = PARAMETRES.get(l.get("parameter_code"));
            if (type == null) throw new IOException("paramètre inconnu : " + l.get("parameter_code"));
            String lit = l.get("bed_id");
            // Chambres seules de la maquette : REA-BED-03 est dans REA-CH-03. Un flux de charge n'a ni chambre ni lit.
            boolean virtuel = lit.isEmpty();
            r.add(new Observation(Integer.parseInt(l.get("offset_seconds")), l.get("patient_id"), l.get("device_id"), l.get("unit_id"),
                    virtuel ? l.get("virtual_slot_id") : lit.replace("-BED-", "-CH-"), virtuel ? "VIRTUEL" : lit, type,
                    Double.parseDouble(l.get("value"))));
        }
        return r;
    }

    private Map<Integer, List<Map<String, String>>> evenements() throws IOException {
        Map<Integer, List<Map<String, String>>> r = new HashMap<>();
        for (Map<String, String> l : csv(dossier.resolve("synthetic/device_events.csv"))) {
            r.computeIfAbsent(Integer.parseInt(l.get("offset_seconds")), s -> new ArrayList<>()).add(l);
        }
        return r;
    }

    /** Les événements écrivent « SYN-REA-MON-03 » là où les mesures écrivent « SYN-REA-MON-003 » : même moniteur. */
    private static String moniteur(String nom, Map<String, Observation> moniteurs) throws IOException {
        if (moniteurs.containsKey(nom)) return nom;
        int i = nom.lastIndexOf('-') + 1;
        String complet = nom.substring(0, i) + String.format("%03d", Integer.parseInt(nom.substring(i)));
        if (!moniteurs.containsKey(complet)) throw new IOException("moniteur inconnu : " + nom);
        return complet;
    }

    // ------------------------------------------------------------------ parcours MIMIC

    /**
     * MAP-01 : urgences, réanimation, médecine, sortie. Les 68 heures du séjour sont ramenées à une minute, proportions
     * gardées. Aucun moniteur : le jeu ne relie ni appareil ni mesure à ce patient.
     */
    private Bilan parcours() throws IOException, InterruptedException {
        List<Map<String, String>> lignes = csv(dossier.resolve("mimic/map01_movements.csv"));
        LocalDateTime debut = date(lignes.getFirst().get("intime"));
        long dureeSource = Duration.between(debut, date(lignes.getLast().get("intime"))).toMillis();
        String hadm = lignes.getFirst().get("hadm_id");
        String id = "MIMIC" + hadm + "-" + Long.toString(System.currentTimeMillis(), 36).toUpperCase();
        Patient patient = patient("MIMIC-" + lignes.getFirst().get("subject_id"));
        Instant depart = maintenant();
        try (SSLSocket sih = connecter("SIH")) {
            for (Map<String, String> l : lignes) {
                long ecoule = Duration.between(debut, date(l.get("intime"))).toMillis();
                Instant heure = depart.plusMillis(Math.round((double) ecoule / dureeSource * DUREE_SECONDES * 1000 / vitesse));
                attendre(sih, heure);
                if (l.get("eventtype").equals("discharge")) {
                    envoyer(sih, CodecAdmission.sortie(id, MotifSortie.RETOUR_DOMICILE, heure));
                } else {
                    envoyer(sih, CodecAdmission.admission(new Sejour(id, patient, l.get("target_unit_id"), l.get("target_room_id"),
                            l.get("target_bed_id"), null, Pathologie.AUTRE.name(),
                            "Rejeu MAP-01, MIMIC-IV Demo 2.2, séjour source " + hadm + ", lits fictifs", null, null, depart, null, null, null)));
                }
            }
        }
        return new Bilan("MAP-01", depart, 0, 0, List.of(id));
    }

    private static LocalDateTime date(String s) { return LocalDateTime.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")); }

    // ------------------------------------------------------------------ outils

    /** Le jeu n'a pas d'identité : le numéro du patient sert de prénom, les autres champs obligatoires sont neutres. */
    private static Patient patient(String ipp) {
        return new Patient(ipp, "Référence", ipp, "F", LocalDate.of(1970, 1, 1), "", "", 0, 0, "", "", "", "", "", "", "", "", "", "", "");
    }

    /** Fichiers simples : pas de guillemets ni de virgule dans les valeurs. */
    private static List<Map<String, String>> csv(Path fichier) throws IOException {
        List<String> lignes = Files.readAllLines(fichier, StandardCharsets.UTF_8);
        String[] noms = lignes.getFirst().split(",", -1);
        List<Map<String, String>> r = new ArrayList<>();
        for (String ligne : lignes.subList(1, lignes.size())) {
            String[] v = ligne.split(",", -1);
            // La ligne de sortie de map01_movements.csv a une colonne de moins que l'en-tête (défaut du jeu d'origine) ; seules
            // ses premières colonnes, bien placées, sont lues.
            if (v.length != noms.length && !ligne.endsWith(",no_bed_on_discharge")) throw new IOException(fichier + " : " + noms.length + " colonnes attendues : " + ligne);
            Map<String, String> l = new HashMap<>();
            for (int i = 0; i < v.length; i++) l.put(noms[i], v[i]);
            r.add(l);
        }
        return r;
    }

    private SSLSocket connecter(String certificat) throws IOException {
        SSLSocket s = (SSLSocket) contextes.apply(certificat).getSocketFactory().createSocket(hote, port);
        try {
            s.setTcpNoDelay(true);
            SSLParameters p = s.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            p.setProtocols(ContexteTls.PROTOCOLES);
            s.setSSLParameters(p);
            s.startHandshake();
            return s;
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    private static void envoyer(SSLSocket s, String lignes) throws IOException {
        s.getOutputStream().write((lignes + "\n").getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
    }

    private static Instant maintenant() { return Instant.ofEpochMilli(System.currentTimeMillis()); }

    /** Attend l'heure dite, avec une ligne vide au SIH de temps en temps : le poste coupe une connexion muette 10 s. */
    private static void attendre(SSLSocket sih, Instant heure) throws IOException, InterruptedException {
        long reste;
        while ((reste = heure.toEpochMilli() - System.currentTimeMillis()) > 0) {
            Thread.sleep(Math.min(reste, 3_000));
            envoyer(sih, "");
        }
    }
}
