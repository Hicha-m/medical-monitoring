package com.medmon.patients;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Un séjour d'un patient dans l'unité surveillée : de l'admission à la sortie. Le lit (chambre) et l'appareil qui y
 * est branché viennent du SIH : c'est ce qui relie les mesures d'un appareil à une personne.
 *
 * @param id          numéro de séjour (unique, un patient peut en avoir plusieurs)
 * @param unite       unité de soins (périmètre du recensement du SIH)
 * @param appareilId  moniteur affecté au lit (peut changer en cours de séjour : appareil remplacé)
 * @param pathologie  code de {@link Pathologie} : décide de la physiologie simulée et des seuils d'alerte
 * @param motif       motif d'hospitalisation tel qu'écrit dans le dossier
 * @param sortiePrevue date de sortie prévue (fin de traitement), ou null
 * @param sortie      date de sortie réelle, null tant que le patient est là
 */
public record Sejour(String id, Patient patient, String unite, String chambre, String lit, String appareilId,
                     String pathologie, String motif, String medecin, String modeEntree, Instant admission,
                     Instant sortiePrevue, Instant sortie, MotifSortie motifSortie) {
    public Sejour {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(patient, "patient");
        Objects.requireNonNull(unite, "unite");
        Objects.requireNonNull(chambre, "chambre");
        Objects.requireNonNull(admission, "admission");
        Objects.requireNonNull(pathologie, "pathologie");
    }

    public boolean enCours() { return sortie == null; }

    public Sejour cloture(Instant quand, MotifSortie pourquoi) {
        return new Sejour(id, patient, unite, chambre, lit, appareilId, pathologie, motif, medecin, modeEntree,
                admission, sortiePrevue, quand, pourquoi);
    }

    public Sejour avecAppareil(String appareil) {
        return new Sejour(id, patient, unite, chambre, lit, appareil, pathologie, motif, medecin, modeEntree,
                admission, sortiePrevue, sortie, motifSortie);
    }

    /** Même séjour, à une autre place (transfert). */
    public Sejour vers(String autreUnite, String autreChambre, String autreLit, String autreAppareil) {
        return new Sejour(id, patient, autreUnite, autreChambre, autreLit, autreAppareil, pathologie, motif, medecin,
                modeEntree, admission, sortiePrevue, sortie, motifSortie);
    }

    /** Même séjour, suivi par un autre médecin jusqu'à une nouvelle date de sortie prévue (changement de service). */
    public Sejour avecSuite(String autreMedecin, Instant nouvelleSortiePrevue) {
        return new Sejour(id, patient, unite, chambre, lit, appareilId, pathologie, motif, autreMedecin, modeEntree,
                admission, nouvelleSortiePrevue, sortie, motifSortie);
    }

    /** Jour d'hospitalisation : J0 le jour de l'admission. */
    public long jour(Instant maintenant) { return Duration.between(admission, maintenant).toDays(); }

    /** La pathologie connue du poste, ou AUTRE (seuils par défaut) si le SIH envoie un code inconnu. */
    public Pathologie pathologieConnue() { return Pathologie.depuisCode(pathologie); }
}
