package com.medmon.moniteurs;

/** État affiché d'un moniteur (F-04, ADR 0031). Un moniteur en a toujours un seul ; le premier qui s'applique, dans cet ordre. */
public enum EtatMoniteur {
    /** Un patient en dépend et il n'est plus relié au poste (câble, réseau, moniteur éteint), ou il est révoqué. */
    DECONNECTE("Déconnecté"),
    /** Il est relié au poste, mais une mesure attendue n'arrive pas : capteur débranché ou en défaut, appareil figé. */
    EN_PANNE("En panne"),
    /** Affecté à un patient, première mesure attendue. */
    ASSOCIE("Associé"),
    /** Affecté à un patient, toutes ses mesures arrivent. */
    CONNECTE("Connecté"),
    /** Affecté à personne : il peut servir au prochain patient. */
    DISPONIBLE("Disponible");

    private final String libelle;

    EtatMoniteur(String libelle) { this.libelle = libelle; }

    public String libelle() { return libelle; }
}
