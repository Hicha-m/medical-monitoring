package com.medmon.web;

import com.medmon.modele.Alerte;
import com.medmon.modele.Mesure;

import java.time.Instant;
import java.util.List;
import java.util.function.Function;

/**
 * Écriture JSON minimale, à la main (pas de bibliothèque) : juste ce dont le tableau de bord a besoin.
 * Les horodatages sont écrits en millisecondes depuis 1970 (UTC).
 */
public final class Json {
    private Json() {}

    /** Chaîne JSON entre guillemets, échappée selon la RFC 8259 ; {@code null} donne {@code null}. */
    public static String texte(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    // Caractères de contrôle, séparateurs de ligne Unicode (gênants dans du JS)
                    // et '<' (évite toute fermeture de balise si le JSON finit dans du HTML).
                    if (c < 0x20 || c == '\u2028' || c == '\u2029' || c == '<') {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    /** Nombre JSON ; NaN et infini n'existent pas en JSON et deviennent {@code null}. */
    public static String nombre(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) return "null";
        if (d == Math.rint(d) && Math.abs(d) < 1e15) return Long.toString((long) d);
        return Double.toString(d);
    }

    /** Instant en millisecondes epoch, ou {@code null}. */
    public static String instant(Instant i) {
        return i == null ? "null" : Long.toString(i.toEpochMilli());
    }

    public static String mesure(Mesure m) {
        return "{\"appareilId\":" + texte(m.appareilId())
                + ",\"patientId\":" + texte(m.patientId())
                + ",\"chambre\":" + texte(m.chambre())
                + ",\"type\":" + texte(m.type().name())
                + ",\"libelle\":" + texte(m.type().libelle())
                + ",\"unite\":" + texte(m.type().unite())
                + ",\"valeur\":" + nombre(m.valeur())
                + ",\"horodatage\":" + instant(m.horodatage())
                + "}";
    }

    /** Le libellé et l'unité sont ajoutés pour que la page reste générique par type de paramètre. */
    public static String alerte(Alerte a) {
        return "{\"id\":" + (a.id() == null ? "null" : a.id().toString())
                + ",\"patientId\":" + texte(a.patientId())
                + ",\"chambre\":" + texte(a.chambre())
                + ",\"type\":" + texte(a.type() == null ? null : a.type().name())
                + ",\"libelle\":" + texte(a.type() == null ? null : a.type().libelle())
                + ",\"unite\":" + texte(a.type() == null ? null : a.type().unite())
                + ",\"niveau\":" + texte(a.niveau() == null ? null : a.niveau().name())
                + ",\"gravite\":" + texte(a.gravite().name())
                + ",\"valeurDeclenchement\":" + nombre(a.valeurDeclenchement())
                + ",\"debut\":" + instant(a.debut())
                + ",\"fin\":" + instant(a.fin())
                + "}";
    }

    /** Résumé d'une minute (tendance sur plusieurs heures ou jours). */
    public static String agregat(com.medmon.modele.AgregatMinute a) {
        return "{\"minute\":" + instant(a.minute())
                + ",\"min\":" + nombre(a.minimum())
                + ",\"max\":" + nombre(a.maximum())
                + ",\"moyenne\":" + nombre(a.moyenne())
                + ",\"nombre\":" + a.nombre()
                + "}";
    }

    public static String agregats(List<com.medmon.modele.AgregatMinute> liste) { return tableau(liste, Json::agregat); }

    public static String mesures(List<Mesure> liste) { return tableau(liste, Json::mesure); }

    public static String alertes(List<Alerte> liste) { return tableau(liste, Json::alerte); }

    public static <T> String tableau(List<T> liste, Function<T, String> ecrire) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < liste.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(ecrire.apply(liste.get(i)));
        }
        return sb.append(']').toString();
    }

    /** Petit objet d'erreur pour les réponses 4xx. */
    /** Seuils sous forme d'objet : {"FREQUENCE_CARDIAQUE":{"min":60,"max":100,"libelle":...,"unite":...}}. */
    public static String seuils(java.util.Map<com.medmon.modele.TypeParametre, com.medmon.modele.Seuil> seuils) {
        StringBuilder sb = new StringBuilder("{");
        boolean premier = true;
        for (var s : seuils.values()) {
            if (!premier) sb.append(',');
            premier = false;
            sb.append(texte(s.type().name())).append(":{\"min\":").append(nombre(s.min()))
              .append(",\"max\":").append(nombre(s.max()))
              .append(",\"critiqueMin\":").append(Double.isNaN(s.critiqueMin()) ? "null" : nombre(s.critiqueMin()))
              .append(",\"critiqueMax\":").append(Double.isNaN(s.critiqueMax()) ? "null" : nombre(s.critiqueMax()))
              .append(",\"libelle\":").append(texte(s.type().libelle()))
              .append(",\"unite\":").append(texte(s.type().unite())).append('}');
        }
        return sb.append('}').toString();
    }

    /** Qui a réglé quel paramètre : {"FREQUENCE_CARDIAQUE":{"par":"medecin","le":...}}. */
    private static String reglages(java.util.Collection<com.medmon.modele.ReglageSeuil> reglages) {
        return reglages.stream().map(r -> texte(r.type().name()) + ":{\"par\":" + texte(r.par()) + ",\"le\":" + instant(r.le()) + "}")
                .collect(java.util.stream.Collectors.joining(",", "{", "}"));
    }

    /** Seuils du service (ADR 0027) : en vigueur, valeurs de la configuration, et qui a réglé quoi. */
    public static String seuilsService(java.util.Map<com.medmon.modele.TypeParametre, com.medmon.modele.Seuil> enVigueur,
                                       java.util.Map<com.medmon.modele.TypeParametre, com.medmon.modele.Seuil> origine,
                                       java.util.Collection<com.medmon.modele.ReglageSeuil> reglages) {
        return "{\"seuils\":" + seuils(enVigueur) + ",\"origine\":" + seuils(origine) + ",\"reglages\":" + reglages(reglages) + "}";
    }

    /** Ce que changerait un seuil du service, en nombre de patients. */
    public static String effetService(com.medmon.admissions.RegistreSejours.EffetService e) {
        return "{\"patients\":" + e.patients() + ",\"touches\":" + e.touches() + ",\"parMaladie\":" + e.parMaladie()
                + ",\"parReglage\":" + e.parReglage() + ",\"horsPlageAvant\":" + e.horsPlageAvant()
                + ",\"horsPlageApres\":" + e.horsPlageApres() + "}";
    }

    public static String acquittement(com.medmon.modele.Acquittement a) {
        return "{\"alerteId\":" + a.alerteId() + ",\"par\":" + texte(a.par()) + ",\"a\":" + instant(a.a()) + "}";
    }

    /** Alerte restée sans réponse : l'alerte complète, le niveau atteint (1 rappel, 2 médecin) et depuis quand. */
    public static String escalade(com.medmon.traitement.Escalade.Evenement e) {
        return "{\"alerte\":" + alerte(e.alerte()) + ",\"niveau\":" + e.niveau() + ",\"a\":" + instant(e.a()) + "}";
    }

    public static String audit(com.medmon.modele.EntreeAudit e) {
        return "{\"horodatage\":" + instant(e.horodatage()) + ",\"utilisateur\":" + texte(e.utilisateur())
                + ",\"action\":" + texte(e.action()) + ",\"detail\":" + texte(e.detail())
                + ",\"adresse\":" + texte(e.adresse()) + "}";
    }

    /**
     * Séjour en cours avec l'identité du patient et ses seuils effectifs (selon sa pathologie). Données de santé :
     * servi seulement aux soignants connectés (/api/sejours, flux SSE protégé).
     */
    public static String sejour(com.medmon.patients.Sejour s,
                                java.util.Map<com.medmon.modele.TypeParametre, com.medmon.modele.Seuil> seuils,
                                Instant maintenant) {
        return sejour(s, seuils, java.util.Map.of(), List.of(), maintenant);
    }

    public static String liaison(com.medmon.reception.SuiviSequences.Liaison l) {
        return "{\"appareilId\":" + texte(l.appareilId()) + ",\"recues\":" + l.recues() + ",\"perdues\":" + l.perdues()
                + ",\"dernierePerte\":" + (l.dernierePerte() == null ? "null" : instant(l.dernierePerte())) + "}";
    }

    public static String mouvement(com.medmon.patients.Mouvement m) {
        return "{\"debut\":" + instant(m.debut()) + ",\"unite\":" + texte(m.unite()) + ",\"chambre\":" + texte(m.chambre())
                + ",\"lit\":" + texte(m.lit()) + ",\"appareilId\":" + texte(m.appareilId()) + "}";
    }

    /**
     * Séjour en cours, avec en plus les seuils réglés à la main : par qui, quand, et les seuils de la pathologie
     * auxquels on peut revenir (ADR 0025).
     */
    public static String sejour(com.medmon.patients.Sejour s,
                                java.util.Map<com.medmon.modele.TypeParametre, com.medmon.modele.Seuil> seuils,
                                java.util.Map<com.medmon.modele.TypeParametre, com.medmon.modele.Seuil> origine,
                                java.util.Collection<com.medmon.modele.ReglageSeuil> reglages, Instant maintenant) {
        var p = s.patient();
        var patho = s.pathologieConnue();
        java.time.LocalDate aujourdhui = maintenant.atZone(java.time.ZoneId.systemDefault()).toLocalDate();
        return "{\"sejour\":" + texte(s.id())
                + ",\"patientId\":" + texte(p.ipp())
                + ",\"unite\":" + texte(s.unite())
                + ",\"chambre\":" + texte(s.chambre())
                + ",\"lit\":" + texte(s.lit())
                + ",\"appareilId\":" + texte(s.appareilId())
                + ",\"nom\":" + texte(p.nom())
                + ",\"prenom\":" + texte(p.prenom())
                + ",\"sexe\":" + texte(p.sexe())
                + ",\"naissance\":" + texte(p.dateNaissance().toString())
                + ",\"age\":" + p.age(aujourdhui)
                + ",\"nir\":" + texte(p.nir())
                + ",\"groupeSanguin\":" + texte(p.groupeSanguin())
                + ",\"tailleCm\":" + p.tailleCm()
                + ",\"poidsKg\":" + nombre(p.poidsKg())
                + ",\"telephone\":" + texte(p.telephone())
                + ",\"adresse\":" + texte(p.adresse() + ", " + p.codePostal() + " " + p.ville())
                + ",\"allergies\":" + texte(p.allergies())
                + ",\"antecedents\":" + texte(p.antecedents())
                + ",\"traitement\":" + texte(p.traitement())
                + ",\"medecinTraitant\":" + texte(p.medecinTraitant())
                + ",\"personnePrevenir\":" + texte(p.personnePrevenir())
                + ",\"lienPrevenir\":" + texte(p.lienPrevenir())
                + ",\"telephonePrevenir\":" + texte(p.telephonePrevenir())
                + ",\"pathologie\":" + texte(s.pathologie())
                + ",\"pathologieLibelle\":" + texte(patho.libelle())
                + ",\"specialite\":" + texte(patho.service())
                + ",\"motif\":" + texte(s.motif())
                + ",\"medecin\":" + texte(s.medecin())
                + ",\"modeEntree\":" + texte(s.modeEntree())
                + ",\"admission\":" + instant(s.admission())
                + ",\"sortiePrevue\":" + instant(s.sortiePrevue())
                + ",\"sortie\":" + instant(s.sortie())
                + ",\"motifSortie\":" + texte(s.motifSortie() == null ? null : s.motifSortie().name())
                + ",\"motifSortieLibelle\":" + texte(s.motifSortie() == null ? null : s.motifSortie().libelle())
                + ",\"seuilsAdaptes\":" + !patho.ajustements().isEmpty()
                + ",\"seuils\":" + seuils(seuils)
                + ",\"seuilsPathologie\":" + seuils(origine)
                + ",\"reglages\":" + reglages(reglages)
                + "}";
    }

    /** Bilan d'un paramètre : résumé et points [min, max, moyenne] (null : pas de mesure pendant ce pas). */
    public static String bilan(com.medmon.modele.BilanParametre b) {
        StringBuilder pts = new StringBuilder("[");
        for (int i = 0; i < b.points().size(); i++) {
            if (i > 0) pts.append(',');
            var p = b.points().get(i);
            pts.append(p == null ? "null" : "[" + nombre(p.minimum()) + "," + nombre(p.maximum()) + "," + nombre(p.moyenne()) + "]");
        }
        return "{\"type\":" + texte(b.type().name())
                + ",\"libelle\":" + texte(b.type().libelle())
                + ",\"unite\":" + texte(b.type().unite())
                + ",\"debut\":" + instant(b.debut())
                + ",\"pasSecondes\":" + b.pasSecondes()
                + ",\"min\":" + nombre(b.minimum())
                + ",\"max\":" + nombre(b.maximum())
                + ",\"moyenne\":" + nombre(b.moyenne())
                + ",\"nombre\":" + b.nombre()
                + ",\"points\":" + pts.append(']')
                + "}";
    }

    public static String erreur(String message) {
        return "{\"erreur\":" + texte(message) + "}";
    }
}
