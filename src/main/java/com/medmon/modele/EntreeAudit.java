package com.medmon.modele;

import java.time.Instant;

/**
 * Ligne du journal d'audit : qui a fait quoi, quand, depuis où. Le journal n'est jamais modifié ni vidé par
 * l'application (ajout seulement) ; il répond à l'exigence de traçabilité des accès aux données de santé.
 *
 * @param action  CONNEXION, CONNEXION_REFUSEE, DECONNEXION, ACQUITTEMENT, DEMARRAGE...
 * @param detail  complément lisible (id d'alerte, raison du refus...)
 * @param adresse adresse IP du poste, ou null pour une action du système
 */
public record EntreeAudit(Instant horodatage, String utilisateur, String action, String detail, String adresse) {}
