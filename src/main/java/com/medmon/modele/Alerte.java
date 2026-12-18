package com.medmon.modele;

import java.time.Instant;

/**
 * Alerte ouverte quand une mesure sort de sa plage, fermée quand le paramètre revient
 * dans la plage. {@code fin} vaut null tant que l'alerte est active.
 * {@code id} vaut null tant que l'alerte n'est pas enregistrée.
 */
public record Alerte(Long id, String patientId, String chambre, TypeParametre type,
                     NiveauAlerte niveau, double valeurDeclenchement,
                     Instant debut, Instant fin) {
    public boolean estActive() { return fin == null; }

    public Alerte avecId(long nouvelId) {
        return new Alerte(nouvelId, patientId, chambre, type, niveau, valeurDeclenchement, debut, fin);
    }

    public Alerte fermee(Instant instantFin) {
        return new Alerte(id, patientId, chambre, type, niveau, valeurDeclenchement, debut, instantFin);
    }
}
