package com.medmon.interop;

import com.medmon.modele.Mesure;
import com.medmon.modele.Seuil;
import com.medmon.modele.TypeParametre;
import com.medmon.patients.Sejour;
import com.medmon.web.Json;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Traduit nos objets en ressources HL7 FHIR R4 : Patient, Encounter (séjour), Observation (constantes, profil
 * « Vital Signs »). Une ressource est une {@code Map} ordonnée, écrite en JSON par {@link #json(Object)} : pas de
 * bibliothèque, comme le reste du projet.
 *
 * <p>Minimisation : l'adresse, le téléphone, le NIR et la personne à prévenir ne sortent pas du poste. Le système qui
 * reçoit les constantes a besoin de savoir de qui il s'agit, pas du dossier administratif.</p>
 */
final class RessourcesFhir {
    static final String LOINC = "http://loinc.org";
    static final String UCUM = "http://unitsofmeasure.org";
    static final String SYSTEME_IPP = "urn:x-medmon:ipp";
    static final String SYSTEME_SEJOUR = "urn:x-medmon:sejour";
    private static final String TERMINOLOGIE = "http://terminology.hl7.org/CodeSystem/";
    private static final Map<String, String> INTERPRETATIONS = Map.of(
            "N", "Normal", "H", "High", "L", "Low", "HH", "Critical high", "LL", "Critical low");
    /** Systolique et diastolique d'un même gonflage partent ensemble, à quelques millisecondes près. */
    private static final Duration MEME_BRASSARD = Duration.ofSeconds(1);

    private RessourcesFhir() {}

    static Map<String, Object> objet(Object... clesEtValeurs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < clesEtValeurs.length; i += 2) {
            if (clesEtValeurs[i + 1] != null) m.put((String) clesEtValeurs[i], clesEtValeurs[i + 1]);
        }
        return m;
    }

    static String json(Object o) {
        if (o instanceof Map<?, ?> m) {
            StringBuilder sb = new StringBuilder("{");
            m.forEach((k, v) -> {
                if (sb.length() > 1) sb.append(',');
                sb.append(Json.texte((String) k)).append(':').append(json(v));
            });
            return sb.append('}').toString();
        }
        if (o instanceof List<?> l) return Json.tableau(l, RessourcesFhir::json);
        if (o instanceof Double d) return Json.nombre(d);
        if (o instanceof Number || o instanceof Boolean) return o.toString();
        return Json.texte(String.valueOf(o));
    }

    static String instant(Instant i) { return i.truncatedTo(ChronoUnit.MILLIS).toString(); }

    static Map<String, Object> patient(Sejour s) {
        var p = s.patient();
        return objet("resourceType", "Patient", "id", p.ipp(),
                "identifier", List.of(objet("use", "usual",
                        "type", concept(TERMINOLOGIE + "v2-0203", "MR", "Medical record number", null),
                        "system", SYSTEME_IPP, "value", p.ipp())),
                "name", List.of(objet("use", "official", "family", p.nom(), "given", List.of(p.prenom()))),
                "gender", p.sexe().equals("F") ? "female" : "male",
                "birthDate", p.dateNaissance().toString());
    }

    static Map<String, Object> sejour(Sejour s) {
        return objet("resourceType", "Encounter", "id", s.id(),
                "identifier", List.of(objet("system", SYSTEME_SEJOUR, "value", s.id())),
                "status", s.enCours() ? "in-progress" : "finished",
                "class", objet("system", TERMINOLOGIE + "v3-ActCode", "code", "IMP", "display", "inpatient encounter"),
                "subject", reference("Patient/" + s.patient().ipp()),
                "participant", s.medecin() == null ? null
                        : List.of(objet("individual", objet("display", s.medecin()))),
                "period", objet("start", instant(s.admission()), "end", s.sortie() == null ? null : instant(s.sortie())),
                "reasonCode", s.motif() == null ? null : List.of(objet("text", s.motif())),
                "location", List.of(objet("location", objet("display", "Unité " + s.unite() + ", chambre " + s.chambre()
                        + (s.lit() == null ? "" : ", lit " + s.lit())))));
    }

    /** Observations d'un patient, les plus récentes d'abord ; systolique et diastolique réunies en une tension. */
    static List<Map<String, Object>> observations(Sejour s, Map<TypeParametre, Seuil> seuils, List<Mesure> mesures) {
        List<Mesure> tri = new ArrayList<>(mesures);
        tri.sort(java.util.Comparator.comparing(Mesure::horodatage).reversed().thenComparing(Mesure::type));
        List<Mesure> diastoliques = new ArrayList<>(tri.stream()
                .filter(m -> m.type() == TypeParametre.PRESSION_DIASTOLIQUE).toList());
        List<Map<String, Object>> r = new ArrayList<>();
        for (Mesure m : tri) {
            if (m.type() == TypeParametre.PRESSION_DIASTOLIQUE) continue;
            if (m.type() != TypeParametre.PRESSION_SYSTOLIQUE) {
                r.add(observation(s, seuils, m));
                continue;
            }
            Mesure dia = diastoliques.stream().filter(d -> Duration.between(d.horodatage(), m.horodatage()).abs()
                    .compareTo(MEME_BRASSARD) <= 0).findFirst().orElse(null);
            if (dia != null) diastoliques.remove(dia);
            r.add(tension(s, seuils, m, dia));
        }
        return r;
    }

    private static Map<String, Object> observation(Sejour s, Map<TypeParametre, Seuil> seuils, Mesure m) {
        CodesLoinc c = CodesLoinc.de(m.type());
        List<Object> codes = new ArrayList<>(List.of(codage(LOINC, c.code, c.nom)));
        if (c == CodesLoinc.SPO2) {
            codes.add(codage(LOINC, CodesLoinc.OXYMETRIE_POULS,
                    "Oxygen saturation in Arterial blood by Pulse oximetry"));
        }
        Map<String, Object> o = entete(s, m, c.code, objet("coding", codes, "text", m.type().libelle()));
        o.putAll(valeur(c, seuils.get(m.type()), m.valeur()));
        return o;
    }

    private static Map<String, Object> tension(Sejour s, Map<TypeParametre, Seuil> seuils, Mesure sys, Mesure dia) {
        Map<String, Object> o = entete(s, sys, CodesLoinc.PANNEAU_TENSION, concept(LOINC, CodesLoinc.PANNEAU_TENSION,
                "Blood pressure panel with all children optional", "Pression artérielle"));
        List<Object> composantes = new ArrayList<>();
        composantes.add(composante(CodesLoinc.PAS, seuils.get(sys.type()), sys.valeur()));
        if (dia != null) composantes.add(composante(CodesLoinc.PAD, seuils.get(dia.type()), dia.valeur()));
        else {
            // Le profil exige les deux composantes : la manquante est dite absente, pas inventée.
            composantes.add(objet("code", concept(LOINC, CodesLoinc.PAD.code, CodesLoinc.PAD.nom, null),
                    "dataAbsentReason", concept(TERMINOLOGIE + "data-absent-reason", "unknown", "Unknown", null)));
        }
        o.put("component", composantes);
        return o;
    }

    private static Map<String, Object> entete(Sejour s, Mesure m, String code, Object concept) {
        Map<String, Object> o = objet("resourceType", "Observation",
                "id", m.patientId() + "-" + code + "-" + m.horodatage().toEpochMilli(),
                "status", "final",
                "category", List.of(concept(TERMINOLOGIE + "observation-category", "vital-signs", "Vital Signs", null)),
                "code", concept,
                "subject", reference("Patient/" + s.patient().ipp()),
                "encounter", reference("Encounter/" + s.id()),
                "effectiveDateTime", instant(m.horodatage()));
        // L'historique ne garde pas l'appareil de chaque mesure (ADR 0016), et il peut changer en cours de séjour :
        // on l'omet alors, plutôt que de désigner celui d'aujourd'hui. (Trouvé par le validateur : un texte vide est interdit.)
        if (m.appareilId() != null && !m.appareilId().isBlank()) o.put("device", objet("display", m.appareilId()));
        return o;
    }

    private static Map<String, Object> composante(CodesLoinc c, Seuil seuil, double v) {
        Map<String, Object> o = objet("code", concept(LOINC, c.code, c.nom, null));
        o.putAll(valeur(c, seuil, v));
        return o;
    }

    private static Map<String, Object> valeur(CodesLoinc c, Seuil seuil, double v) {
        String i = CodesLoinc.interpretation(seuil, v);
        return objet("valueQuantity", quantite(c, v),
                "interpretation", seuil == null ? null
                        : List.of(concept(TERMINOLOGIE + "v3-ObservationInterpretation", i, INTERPRETATIONS.get(i), null)),
                // Les seuils du patient, pas ceux d'un adulte sain : le destinataire lit la même plage que le soignant.
                "referenceRange", seuil == null ? null : List.of(objet("low", quantite(c, seuil.min()),
                        "high", quantite(c, seuil.max()), "text", "Seuils d'alerte réglés pour ce patient")));
    }

    private static Map<String, Object> quantite(CodesLoinc c, double v) {
        return objet("value", Math.round(v * 10) / 10.0, "unit", c.type.unite(), "system", UCUM, "code", c.ucum);
    }

    static Map<String, Object> reference(String cible) { return objet("reference", cible); }

    private static Map<String, Object> codage(String systeme, String code, String nom) {
        return objet("system", systeme, "code", code, "display", nom);
    }

    private static Map<String, Object> concept(String systeme, String code, String nom, String texte) {
        return objet("coding", List.of(codage(systeme, code, nom)), "text", texte);
    }

    /** Paquet de résultats de recherche ({@code Bundle} de type searchset). */
    static Map<String, Object> paquet(String base, String lien, List<Map<String, Object>> ressources) {
        List<Object> entrees = new ArrayList<>();
        for (Map<String, Object> r : ressources) {
            entrees.add(objet("fullUrl", base + "/" + r.get("resourceType") + "/" + r.get("id"), "resource", r,
                    "search", objet("mode", "match")));
        }
        return objet("resourceType", "Bundle", "type", "searchset", "total", ressources.size(),
                "link", List.of(objet("relation", "self", "url", lien)),
                "entry", entrees.isEmpty() ? null : entrees);   // FHIR interdit les tableaux vides
    }

    static Map<String, Object> erreur(String code, String detail) {
        return objet("resourceType", "OperationOutcome", "issue",
                List.of(objet("severity", "error", "code", code, "diagnostics", detail)));
    }

    static Map<String, Object> capacites(String base, Instant date) {
        List<Object> lecture = List.of(objet("code", "read"), objet("code", "search-type"));
        return objet("resourceType", "CapabilityStatement", "status", "active", "date", instant(date),
                "kind", "instance", "software", objet("name", "MedMon"),
                "implementation", objet("description", "Poste de surveillance MedMon, lecture seule", "url", base),
                "fhirVersion", "4.0.1", "format", List.of("json"),
                "rest", List.of(objet("mode", "server",
                        "documentation", "Patients hospitalisés dans l'unité. Session de soignant exigée.",
                        "resource", List.of(
                                objet("type", "Patient", "interaction", lecture,
                                        "searchParam", List.of(parametre("identifier", "token", "IPP")),
                                        "operation", List.of(objet("name", "everything", "definition",
                                                "http://hl7.org/fhir/OperationDefinition/Patient-everything"))),
                                objet("type", "Encounter", "interaction", lecture,
                                        "searchParam", List.of(parametre("patient", "reference", "IPP"))),
                                objet("type", "Observation", "interaction", List.of(objet("code", "search-type")),
                                        "profile", "http://hl7.org/fhir/StructureDefinition/vitalsigns",
                                        "searchParam", List.of(
                                                parametre("patient", "reference", "IPP, obligatoire"),
                                                parametre("code", "token", "codes LOINC séparés par des virgules"),
                                                parametre("date", "date", "ge et le ; 10 dernières minutes par défaut")),
                                        "operation", List.of(objet("name", "lastn", "definition",
                                                "http://hl7.org/fhir/OperationDefinition/Observation-lastn")))))));
    }

    private static Map<String, Object> parametre(String nom, String type, String doc) {
        return objet("name", nom, "type", type, "documentation", doc);
    }
}
