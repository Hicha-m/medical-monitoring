package com.medmon.interop;

import com.medmon.modele.Mesure;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Sejour;
import com.medmon.persistance.MesureRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Interopérabilité en lecture seule (ADR 0024) : un autre logiciel de l'hôpital lit les constantes d'un patient
 * hospitalisé dans les formats standard, HL7 FHIR R4 et HL7 v2.6. Ne connaît pas HTTP : {@code ServeurWeb} donne le
 * chemin et les paramètres, vérifie la session et note l'accès au journal d'audit.
 */
public final class ServiceInterop {
    static final Duration PERIODE_PAR_DEFAUT = Duration.ofMinutes(10);
    static final Duration PERIODE_MAX = Duration.ofHours(6);
    static final int NOMBRE_PAR_DEFAUT = 100;
    static final int NOMBRE_MAX = 1000;

    /** @param patient IPP dont les données sont dans la réponse (pour l'audit), ou null */
    public record Reponse(int statut, String type, String corps, String patient) {}

    /** Requête refusée, rendue sous forme d'{@code OperationOutcome}. */
    private static final class Refus extends RuntimeException {
        final int statut;
        final String code;

        Refus(int statut, String code, String message) {
            super(message);
            this.statut = statut;
            this.code = code;
        }
    }

    private final Supplier<List<Sejour>> enCours;
    private final Function<String, Optional<Sejour>> parPatient;
    private final Function<Sejour, Map<TypeParametre, Seuil>> seuils;
    private final MesureRepository mesures;
    private final Supplier<List<Mesure>> dernieres;
    private final Clock horloge;
    private final AtomicLong sequence = new AtomicLong();

    public ServiceInterop(Supplier<List<Sejour>> enCours, Function<String, Optional<Sejour>> parPatient,
                          Function<Sejour, Map<TypeParametre, Seuil>> seuils, MesureRepository mesures,
                          Supplier<List<Mesure>> dernieres, Clock horloge) {
        this.enCours = Objects.requireNonNull(enCours, "enCours");
        this.parPatient = Objects.requireNonNull(parPatient, "parPatient");
        this.seuils = Objects.requireNonNull(seuils, "seuils");
        this.mesures = Objects.requireNonNull(mesures, "mesures");
        this.dernieres = Objects.requireNonNull(dernieres, "dernieres");
        this.horloge = Objects.requireNonNull(horloge, "horloge");
    }

    /**
     * GET /fhir/...
     *
     * @param base   adresse publique du service, ex. {@code https://localhost:8443/fhir}
     * @param chemin ce qui suit la base, ex. {@code /Patient/800000001}
     */
    public Reponse fhir(String base, String chemin, Map<String, String> p) {
        try {
            String[] c = chemin.replaceAll("^/+|/+$", "").split("/");
            Instant maintenant = horloge.instant();
            return switch (c[0]) {
                case "metadata" -> fhir(RessourcesFhir.capacites(base, maintenant), null);
                case "Patient" -> patients(base, c, p);
                case "Encounter" -> sejours(base, c, p);
                case "Observation" -> observations(base, c, p, maintenant);
                default -> throw new Refus(404, "not-supported", "ressource non servie : voir " + base + "/metadata");
            };
        } catch (Refus r) {
            return new Reponse(r.statut, "application/fhir+json; charset=utf-8",
                    RessourcesFhir.json(RessourcesFhir.erreur(r.code, r.getMessage())), null);
        }
    }

    /** GET /hl7/oru?patient=IPP : message ORU^R01 avec la dernière valeur de chaque constante. */
    public Reponse oru(Map<String, String> p) {
        Sejour s = parPatient.apply(p.getOrDefault("patient", "")).orElse(null);
        if (s == null) return new Reponse(404, "text/plain; charset=utf-8", "patient inconnu ou sorti", null);
        Instant maintenant = horloge.instant();
        String numero = maintenant.toEpochMilli() + "-" + sequence.incrementAndGet();
        // Type MIME enregistré pour HL7 v2 en notation « barres verticales ».
        return new Reponse(200, "application/hl7-v2+er7; charset=utf-8", MessageHl7.oru(s, seuils.apply(s),
                dernieresDe(s), maintenant, ZoneId.systemDefault(), numero), s.patient().ipp());
    }

    private Reponse patients(String base, String[] c, Map<String, String> p) {
        if (c.length == 1) {
            String id = p.get("identifier");
            if (id != null) id = id.substring(id.indexOf('|') + 1);
            String cherche = id;
            List<Map<String, Object>> l = enCours.get().stream()
                    .filter(s -> cherche == null || s.patient().ipp().equals(cherche)).map(RessourcesFhir::patient).toList();
            return fhir(RessourcesFhir.paquet(base, base + "/Patient" + (id == null ? "" : "?identifier=" + url(id)), l),
                    cherche == null ? "tous" : cherche);
        }
        Sejour s = sejourDe(c[1]);
        if (c.length == 2) return fhir(RessourcesFhir.patient(s), s.patient().ipp());
        if (c.length == 3 && c[2].equals("$everything")) {
            List<Map<String, Object>> l = new ArrayList<>(List.of(RessourcesFhir.patient(s), RessourcesFhir.sejour(s)));
            l.addAll(RessourcesFhir.observations(s, seuils.apply(s), dernieresDe(s)));
            return fhir(RessourcesFhir.paquet(base, base + "/Patient/" + url(c[1]) + "/$everything", l), s.patient().ipp());
        }
        throw new Refus(404, "not-supported", "opération non servie");
    }

    private Reponse sejours(String base, String[] c, Map<String, String> p) {
        if (c.length == 1) {
            Sejour s = sejourDe(patientDemande(p));
            return fhir(RessourcesFhir.paquet(base, base + "/Encounter?patient=" + url(s.patient().ipp()),
                    List.of(RessourcesFhir.sejour(s))), s.patient().ipp());
        }
        Sejour s = enCours.get().stream().filter(x -> x.id().equals(c[1])).findFirst()
                .orElseThrow(() -> new Refus(404, "not-found", "séjour inconnu ou terminé"));
        return fhir(RessourcesFhir.sejour(s), s.patient().ipp());
    }

    private Reponse observations(String base, String[] c, Map<String, String> p, Instant maintenant) {
        boolean derniers = c.length == 2 && c[1].equals("$lastn");
        if (c.length > 1 && !derniers) throw new Refus(404, "not-supported", "lecture par recherche : Observation?patient=...");
        Sejour s = sejourDe(patientDemande(p));
        Set<TypeParametre> types = types(p.get("code"));
        String lien = base + "/Observation" + (derniers ? "/$lastn" : "") + "?patient=" + url(s.patient().ipp())
                + (p.get("code") == null ? "" : "&code=" + url(p.get("code")));
        if (derniers) {
            List<Mesure> l = dernieresDe(s).stream().filter(m -> types.contains(m.type())).toList();
            return fhir(RessourcesFhir.paquet(base, lien, RessourcesFhir.observations(s, seuils.apply(s), l)), s.patient().ipp());
        }
        Instant jusqua = p.containsKey("le") ? date(p.get("le"), true) : maintenant;
        Instant depuis = p.containsKey("ge") ? date(p.get("ge"), false) : jusqua.minus(PERIODE_PAR_DEFAUT);
        if (depuis.isAfter(jusqua) || Duration.between(depuis, jusqua).compareTo(PERIODE_MAX) > 0) {
            throw new Refus(400, "too-costly", "période de 6 h au plus par requête, début avant la fin");
        }
        // Un patient ne donne pas accès aux mesures d'avant son séjour.
        if (depuis.isBefore(s.admission())) depuis = s.admission();
        List<Mesure> l = new ArrayList<>();
        if (!depuis.isAfter(jusqua)) {
            for (TypeParametre t : types) l.addAll(mesures.historique(s.patient().ipp(), t, depuis, jusqua));
        }
        int nombre = nombre(p.get("_count"));
        List<Map<String, Object>> o = RessourcesFhir.observations(s, seuils.apply(s), l);
        Map<String, Object> paquet = RessourcesFhir.paquet(base, lien + "&date=ge" + depuis + "&date=le" + jusqua + "&_count=" + nombre,
                o.subList(0, Math.min(nombre, o.size())));
        paquet.put("total", o.size());   // nombre trouvé, même si la réponse est coupée à _count
        return fhir(paquet, s.patient().ipp());
    }

    private static Reponse fhir(Map<String, Object> ressource, String patient) {
        return new Reponse(200, "application/fhir+json; charset=utf-8", RessourcesFhir.json(ressource), patient);
    }

    private List<Mesure> dernieresDe(Sejour s) {
        return dernieres.get().stream().filter(m -> m.patientId().equals(s.patient().ipp())).toList();
    }

    private Sejour sejourDe(String ipp) {
        return parPatient.apply(ipp).orElseThrow(() -> new Refus(404, "not-found", "patient inconnu ou sorti"));
    }

    private static String patientDemande(Map<String, String> p) {
        String v = p.getOrDefault("patient", p.get("subject"));
        if (v == null || v.isBlank()) throw new Refus(400, "required", "paramètre 'patient' obligatoire");
        return v.startsWith("Patient/") ? v.substring(8) : v;
    }

    /** Codes LOINC demandés, avec ou sans système ({@code http://loinc.org|8867-4}) ; tous si absent. */
    private static Set<TypeParametre> types(String codes) {
        if (codes == null || codes.isBlank()) return EnumSet.allOf(TypeParametre.class);
        Set<TypeParametre> r = EnumSet.noneOf(TypeParametre.class);
        for (String brut : codes.split(",")) {
            String code = brut.substring(brut.indexOf('|') + 1).strip();
            for (CodesLoinc c : CodesLoinc.values()) {
                boolean tension = c == CodesLoinc.PAS || c == CodesLoinc.PAD;
                // La tension est une seule observation : demander l'une de ses composantes la donne entière.
                if (c.code.equals(code) || (c == CodesLoinc.SPO2 && code.equals(CodesLoinc.OXYMETRIE_POULS))) {
                    r.add(c.type);
                    if (tension) r.addAll(EnumSet.of(TypeParametre.PRESSION_SYSTOLIQUE, TypeParametre.PRESSION_DIASTOLIQUE));
                } else if (tension && code.equals(CodesLoinc.PANNEAU_TENSION)) r.add(c.type);
            }
        }
        return r;   // code inconnu : recherche valide, sans résultat
    }

    private static int nombre(String v) {
        if (v == null) return NOMBRE_PAR_DEFAUT;
        try {
            return Math.max(1, Math.min(NOMBRE_MAX, Integer.parseInt(v)));
        } catch (NumberFormatException e) {
            throw new Refus(400, "value", "_count : un entier");
        }
    }

    /** Une date sans heure couvre toute la journée : son début pour « ge », sa fin pour « le ». */
    private static Instant date(String v, boolean fin) {
        try {
            return v.length() == 10
                    ? LocalDate.parse(v).plusDays(fin ? 1 : 0).atStartOfDay(ZoneId.systemDefault()).toInstant()
                    : OffsetDateTime.parse(v).toInstant();
        } catch (DateTimeParseException e) {
            throw new Refus(400, "value", "date attendue au format 2026-12-21 ou 2026-12-21T10:00:00Z : " + v);
        }
    }

    private static String url(String s) { return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8); }

    /**
     * FHIR répète le paramètre {@code date} ({@code date=ge...&date=le...}). Rend une table où les bornes sont sous
     * les clés {@code ge} et {@code le} ; tout autre préfixe est refusé plus loin comme date invalide.
     */
    public static void ajouterBorne(Map<String, String> p, String valeur) {
        if (valeur.startsWith("le")) p.put("le", valeur.substring(2));
        else p.put("ge", valeur.startsWith("ge") ? valeur.substring(2) : valeur);
    }
}
