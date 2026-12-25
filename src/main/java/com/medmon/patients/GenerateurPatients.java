package com.medmon.patients;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Fabrique des patients fictifs mais crédibles, de façon pseudo-aléatoire et reproductible : même graine, mêmes
 * patients dans le même ordre (une démonstration se rejoue à l'identique). Chaque admission a son propre tirage,
 * dérivé de la graine et de son numéro : ajouter un champ ne change pas les patients suivants.
 * <p>Sources : listes de prénoms et noms fréquents en France (resources/patients), pathologies de {@link Pathologie}
 * (âge, sexe, antécédents, durée de séjour), groupes sanguins à leur fréquence française, taille et poids selon le
 * sexe, NIR (numéro de sécurité sociale) avec sa clé de contrôle, téléphones dans les plages réservées aux fictions
 * par l'ARCEP (01 99 00, 06 39 98) : aucun numéro attribué à une vraie personne.</p>
 * Les homonymes existent (listes finies) : comme à l'hôpital, l'écran affiche toujours la date de naissance et l'IPP
 * à côté du nom (identitovigilance).
 * Non thread-safe : un générateur par hôpital simulé.
 */
public final class GenerateurPatients {

    /** Ce que le SIH sait d'un patient qui arrive : son identité et le motif de son séjour. */
    public record Admission(int numero, Patient patient, Pathologie pathologie, String motif, String medecin,
                            String modeEntree, double dureeJours, MotifSortie issue, double momentIssue) {}

    private static final List<String> PRENOMS_F = liste("prenoms-f.txt");
    private static final List<String> PRENOMS_M = liste("prenoms-m.txt");
    private static final List<String> NOMS = liste("noms.txt");
    private static final List<String> RUES = liste("rues.txt");
    private static final List<String[]> VILLES = liste("villes.txt").stream().map(l -> l.split(";")).toList();
    private static final String[] TYPES_VOIE = {"rue", "avenue", "boulevard", "chemin", "impasse", "allée", "place", "traverse"};
    private static final String[] GROUPES = {"O+", "A+", "B+", "AB+", "O-", "A-", "B-", "AB-"};
    /** Fréquences en France (Établissement français du sang), en % : O+ 36, A+ 37, B+ 9, AB+ 3, O- 6, A- 7, B- 1, AB- 1. */
    private static final int[] FREQ_GROUPES = {36, 37, 9, 3, 6, 7, 1, 1};
    private static final String[] ALLERGIES = {"Pénicilline", "Produits de contraste iodés", "Latex", "Anti-inflammatoires (AINS)",
            "Sulfamides", "Codéine", "Arachide"};
    private static final String[] ANTECEDENTS_COURANTS = {"Hypertension artérielle", "Dyslipidémie", "Diabète de type 2",
            "Tabagisme actif", "Appendicectomie", "Hypothyroïdie", "Syndrome d'apnées du sommeil", "Dépression"};
    private static final String[] LIENS = {"Conjoint", "Conjointe", "Fille", "Fils", "Sœur", "Frère", "Ami", "Amie", "Mère", "Père"};
    private static final String[] MODES = {"Urgences", "Urgences", "Urgences", "Programmé", "Transfert d'un autre service"};

    private final long graine;
    private final Map<String, List<String>> medecinsParService = new HashMap<>();
    private final List<Patient> dejaVenus = new ArrayList<>();
    private int compteur;

    public GenerateurPatients(long graine) {
        this.graine = graine;
    }

    /** Numéro de la prochaine admission (commence à 1). */
    public int prochainNumero() { return compteur + 1; }

    /**
     * Admission suivante. Environ 4 % des admissions sont des réhospitalisations d'un patient déjà venu : même IPP,
     * même identité, nouveau séjour.
     */
    public Admission suivante(LocalDate aujourdhui) {
        return suivante(aujourdhui, p -> true, UniteSoins.USC);
    }

    /**
     * @param unite       service d'admission : décide des pathologies possibles
     * @param peutRevenir faux pour un patient déjà venu qui ne peut pas être réadmis : encore hospitalisé, ou décédé
     */
    public Admission suivante(LocalDate aujourdhui, java.util.function.Predicate<Patient> peutRevenir, UniteSoins unite) {
        int n = ++compteur;
        SplittableRandom r = tirage(n);
        Pathologie p = tirerPathologie(r, unite);
        Patient patient = null;
        if (!dejaVenus.isEmpty() && r.nextDouble() < 0.04) {
            Patient ancien = dejaVenus.get(r.nextInt(dejaVenus.size()));
            int age = ancien.age(aujourdhui);
            if (age >= p.ageMin() && age <= p.ageMax() && peutRevenir.test(ancien)) patient = ancien;
        }
        if (patient == null) {
            patient = patient(n, p, aujourdhui, r);
            dejaVenus.add(patient);
        }
        double duree = p.joursMin() + r.nextDouble() * (p.joursMax() - p.joursMin());
        MotifSortie issue = issue(p, r);
        // Une aggravation survient plutôt dans la première moitié du séjour ; une sortie normale, à la fin.
        double moment = issue == MotifSortie.DECES || issue == MotifSortie.TRANSFERT_REANIMATION
                ? 0.15 + r.nextDouble() * 0.5 : issue == MotifSortie.SORTIE_CONTRE_AVIS ? 0.3 + r.nextDouble() * 0.5 : 1;
        return new Admission(n, patient, p, p.libelle(), medecin(p.service()), MODES[r.nextInt(MODES.length)],
                duree, issue, moment);
    }

    /** Part des patients transférés qui meurent en réanimation (choix de l'équipe, comme les autres risques). */
    private static final double DECES_APRES_TRANSFERT = 0.15;

    /**
     * Suite du séjour d'un patient transféré en réanimation : même patient, même pathologie, mais un nouveau médecin, une
     * nouvelle durée et une nouvelle issue. {@code dureeJours} compte à partir du transfert.
     */
    public Admission suiteEnReanimation(Admission a) {
        SplittableRandom r = tirage(-a.numero());
        boolean deces = r.nextDouble() < DECES_APRES_TRANSFERT;
        return new Admission(a.numero(), a.patient(), a.pathologie(), a.motif(), medecin("Réanimation"), a.modeEntree(),
                3 + r.nextDouble() * 5, deces ? MotifSortie.DECES : MotifSortie.TRANSFERT_SERVICE,
                deces ? 0.15 + r.nextDouble() * 0.5 : 1);
    }

    private SplittableRandom tirage(long n) {
        // Graine brassée : des graines voisines donnent sinon des premiers tirages presque identiques.
        return new SplittableRandom(new SplittableRandom(graine * 0x9E3779B97F4A7C15L + n).nextLong());
    }

    private static Pathologie tirerPathologie(SplittableRandom r, UniteSoins unite) {
        int total = 0;
        for (Pathologie p : Pathologie.values()) if (p.unite() == unite) total += p.frequence();
        int t = r.nextInt(total);
        for (Pathologie p : Pathologie.values()) {
            if (p.unite() != unite) continue;
            t -= p.frequence();
            if (t < 0) return p;
        }
        throw new IllegalStateException();
    }

    private static MotifSortie issue(Pathologie p, SplittableRandom r) {
        double x = r.nextDouble();
        if ((x -= p.risqueDeces()) < 0) return MotifSortie.DECES;
        if ((x -= p.risqueReanimation()) < 0) return MotifSortie.TRANSFERT_REANIMATION;
        // On ne rentre pas chez soi depuis la réanimation : un autre service prend le relais.
        if (p.unite() == UniteSoins.REA) return (x -= 0.1) < 0 ? MotifSortie.TRANSFERT_SSR : MotifSortie.TRANSFERT_SERVICE;
        if ((x -= 0.01) < 0) return MotifSortie.SORTIE_CONTRE_AVIS;
        if ((x -= 0.12) < 0) return MotifSortie.TRANSFERT_SSR;
        if ((x -= 0.08) < 0) return MotifSortie.TRANSFERT_SERVICE;
        return MotifSortie.RETOUR_DOMICILE;
    }

    /** Identité complète d'un nouveau patient pour le numéro d'admission {@code n}. */
    Patient patient(int n, Pathologie p, LocalDate aujourdhui, SplittableRandom r) {
        boolean femme = r.nextDouble() < p.partFemmes();
        String sexe = femme ? "F" : "M";
        String prenom = un(r, femme ? PRENOMS_F : PRENOMS_M);
        String nom = un(r, NOMS);
        int age = p.ageMin() + r.nextInt(p.ageMax() - p.ageMin() + 1);
        LocalDate naissance = aujourdhui.minusYears(age).minusDays(1 + r.nextInt(364));
        String[] ville = VILLES.get(r.nextInt(VILLES.size()));
        // Taille et poids : moyennes françaises adultes (≈ 176 cm / 80 kg et 163 cm / 66 kg), dispersion réaliste.
        int taille = (int) Math.round((femme ? 163 : 176) + gauss(r) * 7);
        double imc = Math.max(17, Math.min(45, 25.5 + gauss(r) * 4.5));
        double poids = Math.round(imc * Math.pow(taille / 100.0, 2) * 10) / 10.0;
        String allergies = r.nextDouble() < 0.72 ? "Aucune connue"
                : r.nextDouble() < 0.85 ? un(r, ALLERGIES) : un(r, ALLERGIES) + ", " + un(r, ALLERGIES);
        List<String> atcd = new ArrayList<>();
        if (!p.antecedents().isEmpty()) atcd.add(un(r, p.antecedents()));
        if (!p.antecedents().isEmpty() && r.nextDouble() < 0.5) atcd.add(un(r, p.antecedents()));
        if (age > 50 && r.nextDouble() < 0.4) atcd.add(un(r, ANTECEDENTS_COURANTS));
        String antecedents = String.join(", ", atcd.stream().distinct().toList());
        String[] prevenir = personneAPrevenir(r, nom, age);
        String adresse = (1 + r.nextInt(180)) + " " + TYPES_VOIE[r.nextInt(TYPES_VOIE.length)] + " " + un(r, RUES);
        return new Patient(ipp(n), nom, prenom, sexe, naissance, nir(femme, naissance, ville[2], r),
                groupe(r), taille, poids, telephoneFictif(r), adresse, ville[1], ville[0], allergies,
                antecedents.isEmpty() ? "Aucun" : antecedents, p.traitement().isEmpty() ? "—" : p.traitement(),
                "Dr " + un(r, r.nextBoolean() ? PRENOMS_F : PRENOMS_M) + " " + un(r, NOMS),
                prevenir[0], prevenir[1], prevenir[2]);
    }

    /**
     * IPP de 9 chiffres commençant par 4, unique pour chaque numéro d'admission : n × 48271 est une bijection
     * modulo 10⁸ (48271 est premier avec 10⁸), décalée par la graine.
     */
    String ipp(long n) {
        long x = Math.floorMod(n * 48_271L + graine * 7_919L, 100_000_000L);
        return "4" + String.format(Locale.ROOT, "%08d", x);
    }

    private String[] personneAPrevenir(SplittableRandom r, String nomPatient, int age) {
        String lien = LIENS[r.nextInt(LIENS.length)];
        if (age < 30 && (lien.equals("Fille") || lien.equals("Fils"))) lien = r.nextBoolean() ? "Mère" : "Père";
        if (age > 60 && (lien.equals("Mère") || lien.equals("Père"))) lien = r.nextBoolean() ? "Fille" : "Fils";
        boolean femme = lien.equals("Conjointe") || lien.equals("Fille") || lien.equals("Sœur") || lien.equals("Amie")
                || lien.equals("Mère");
        boolean memeNom = !lien.startsWith("Ami") && !lien.startsWith("Conjoint") || r.nextBoolean();
        String nom = memeNom ? nomPatient : un(r, NOMS);
        return new String[] {un(r, femme ? PRENOMS_F : PRENOMS_M) + " " + nom, lien, telephoneFictif(r)};
    }

    /** Médecins du service, tirés une fois par graine (deux par service), puis attribués à tour de rôle au hasard. */
    private String medecin(String service) {
        List<String> m = medecinsParService.computeIfAbsent(service, s -> {
            SplittableRandom r = new SplittableRandom(graine ^ s.hashCode());
            return List.of("Dr " + un(r, PRENOMS_F) + " " + un(r, NOMS), "Dr " + un(r, PRENOMS_M) + " " + un(r, NOMS));
        });
        return m.get((compteur * 31 + service.length()) % m.size());
    }

    /**
     * NIR : sexe (1/2), année et mois de naissance, département et commune de naissance, rang, puis la clé
     * 97 − (numéro modulo 97). La Corse (2A/2B) n'est pas tirée : la clé s'y calcule autrement.
     */
    static String nir(boolean femme, LocalDate naissance, String departement, SplittableRandom r) {
        String corps = (femme ? "2" : "1") + String.format(Locale.ROOT, "%02d%02d", naissance.getYear() % 100,
                naissance.getMonthValue()) + departement + String.format(Locale.ROOT, "%03d%03d",
                1 + r.nextInt(900), 1 + r.nextInt(999));
        long cle = 97 - Long.parseLong(corps) % 97;
        return corps + String.format(Locale.ROOT, "%02d", cle);
    }

    /** Clé de contrôle d'un NIR de 15 chiffres. */
    public static boolean nirValide(String nir) {
        if (nir == null || !nir.matches("\\d{15}")) return false;
        return 97 - Long.parseLong(nir.substring(0, 13)) % 97 == Long.parseLong(nir.substring(13));
    }

    /** Numéros réservés par l'ARCEP aux œuvres de fiction : 01 99 00 xx xx et 06 39 98 xx xx. */
    static String telephoneFictif(SplittableRandom r) {
        String prefixe = r.nextDouble() < 0.7 ? "06 39 98" : "01 99 00";
        return prefixe + String.format(Locale.ROOT, " %02d %02d", r.nextInt(100), r.nextInt(100));
    }

    private static String groupe(SplittableRandom r) {
        int t = r.nextInt(100);
        for (int i = 0; i < GROUPES.length; i++) {
            t -= FREQ_GROUPES[i];
            if (t < 0) return GROUPES[i];
        }
        return GROUPES[0];
    }

    private static double gauss(SplittableRandom r) { return r.nextGaussian(); }

    private static String un(SplittableRandom r, List<String> l) { return l.get(r.nextInt(l.size())); }

    private static String un(SplittableRandom r, String[] t) { return t[r.nextInt(t.length)]; }

    private static List<String> liste(String fichier) {
        try (InputStream in = GenerateurPatients.class.getResourceAsStream("/patients/" + fichier)) {
            if (in == null) throw new IllegalStateException("liste introuvable : /patients/" + fichier);
            List<String> r = new ArrayList<>();
            try (BufferedReader b = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                for (String l; (l = b.readLine()) != null; ) {
                    l = l.strip();
                    if (!l.isEmpty() && !l.startsWith("#")) r.add(l);
                }
            }
            return List.copyOf(r);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
