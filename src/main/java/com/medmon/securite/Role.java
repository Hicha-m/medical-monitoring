package com.medmon.securite;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * Rôle d'un compte (ADR 0019). Chacun n'a que les droits de son travail : l'administrateur gère les comptes et les
 * appareils mais ne voit aucun patient, et un soignant ne peut ni créer de compte ni révoquer un appareil.
 */
public enum Role {
    INFIRMIER("Infirmier", Droit.CONSULTER, Droit.ACQUITTER, Droit.LIBERER_LIT),
    MEDECIN("Médecin", Droit.CONSULTER, Droit.ACQUITTER, Droit.LIBERER_LIT, Droit.REGLER_SEUILS, Droit.EXPORTER),
    ADMIN("Administrateur", Droit.ADMINISTRER);

    private final String libelle;
    private final Set<Droit> droits;

    Role(String libelle, Droit premier, Droit... autres) {
        this.libelle = libelle;
        this.droits = Collections.unmodifiableSet(EnumSet.of(premier, autres));
    }

    public String libelle() { return libelle; }

    public Set<Droit> droits() { return droits; }

    public boolean peut(Droit droit) { return droits.contains(droit); }

    /** Lit un rôle saisi au clavier ou dans un formulaire (casse indifférente). */
    public static Role lire(String texte) {
        try {
            return valueOf(texte.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("rôle inconnu : " + texte + " (infirmier, medecin ou admin)");
        }
    }
}
