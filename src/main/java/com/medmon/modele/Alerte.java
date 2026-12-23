package com.medmon.modele;

import java.time.Instant;

/**
 * Alerte ouverte quand une mesure sort durablement de sa plage (ou quand le signal est perdu),
 * fermée quand le paramètre revient durablement dans la plage. {@code fin} vaut null tant que
 * l'alerte est active. {@code id} vaut null tant que l'alerte n'est pas enregistrée.
 */
public record Alerte(Long id, String patientId, String chambre, TypeParametre type,
                     NiveauAlerte niveau, Gravite gravite, double valeurDeclenchement,
                     Instant debut, Instant fin) {
    public Alerte {
        if (gravite == null) gravite = Gravite.AVERTISSEMENT;
    }

    /** Alerte de gravité {@link Gravite#AVERTISSEMENT}. */
    public Alerte(Long id, String patientId, String chambre, TypeParametre type,
                  NiveauAlerte niveau, double valeurDeclenchement, Instant debut, Instant fin) {
        this(id, patientId, chambre, type, niveau, Gravite.AVERTISSEMENT, valeurDeclenchement, debut, fin);
    }

    public boolean estActive() { return fin == null; }

    public Alerte avecId(long nouvelId) {
        return new Alerte(nouvelId, patientId, chambre, type, niveau, gravite, valeurDeclenchement, debut, fin);
    }

    public Alerte dansChambre(String nouvelle) {
        return new Alerte(id, patientId, nouvelle, type, niveau, gravite, valeurDeclenchement, debut, fin);
    }

    public Alerte fermee(Instant instantFin) {
        return new Alerte(id, patientId, chambre, type, niveau, gravite, valeurDeclenchement, debut, instantFin);
    }
}
