package com.medmon.patients;

import java.time.LocalDate;
import java.time.Period;
import java.util.Objects;

/**
 * Identité et dossier administratif d'un patient, tels que le système d'information de l'hôpital (SIH) les transmet
 * au poste de surveillance à l'admission. Les données sont fictives (générées par {@link GenerateurPatients}) mais
 * ont la forme des vraies : NIR avec sa clé, numéros de téléphone de la plage réservée aux fictions.
 * <p>Les mesures, elles, ne portent que l'IPP : l'identité est dans une table à part (pseudonymisation des mesures).</p>
 *
 * @param ipp identifiant permanent du patient dans l'hôpital (9 chiffres), le même d'un séjour à l'autre
 * @param sexe « F » ou « M »
 */
public record Patient(String ipp, String nom, String prenom, String sexe, LocalDate dateNaissance, String nir,
                      String groupeSanguin, int tailleCm, double poidsKg, String telephone, String adresse,
                      String codePostal, String ville, String allergies, String antecedents, String traitement,
                      String medecinTraitant, String personnePrevenir, String lienPrevenir, String telephonePrevenir) {
    public Patient {
        Objects.requireNonNull(ipp, "ipp");
        Objects.requireNonNull(nom, "nom");
        Objects.requireNonNull(prenom, "prenom");
        Objects.requireNonNull(dateNaissance, "dateNaissance");
        if (!"F".equals(sexe) && !"M".equals(sexe)) throw new IllegalArgumentException("sexe F ou M attendu : " + sexe);
    }

    /** Âge en années révolues à la date donnée. */
    public int age(LocalDate a) { return Period.between(dateNaissance, a).getYears(); }

    /** « DUPONT Jeanne » : nom en capitales, comme sur un bracelet d'identification. */
    public String nomAffiche() { return nom.toUpperCase(java.util.Locale.FRANCE) + " " + prenom; }

    /** Indice de masse corporelle (kg/m²). */
    public double imc() { return poidsKg / Math.pow(tailleCm / 100.0, 2); }
}
