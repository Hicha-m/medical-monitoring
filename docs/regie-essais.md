# Essais des scénarios de la régie contre le poste de surveillance

Chaque scénario de la bibliothèque a été joué par `e2e/scenarios-regie.js` sur un patient simulé, contre le vrai
poste (PostgreSQL, TLS mutuel, réglages par défaut de `config.properties`), épisodes aléatoires coupés. Le script lit
les alertes du poste (`/api/alertes/recentes`) et les compteurs de rejet (`/api/sante`). Instants comptés depuis le
lancement du scénario. Date : 19/12/2026.

**Lecture.** Une alerte dont la gravité monte (avertissement → critique) garde l'heure de début de l'épisode : le
poste ferme l'avertissement et ouvre la critique avec le même début. Une alerte SIGNAL_PERDU est datée de la
dernière mesure reçue (d'où un instant légèrement négatif).

## Résultat : 27 scénarios sur 27 conformes à l'attendu (après 2 corrections)

| Scénario | Observé sur le poste | Verdict |
| --- | --- | --- |
| Arrêt cardiaque (décès) | FC CRITIQUE haute à 3,0 s (172 bpm) ; FC CRITIQUE basse à 11 s (0 bpm) ; FR CRITIQUE à 13 s ; SpO2 SIGNAL_PERDU à 25 s ; PAS 46 et PAD 20 CRITIQUES à 37 s (mesure suivante du brassard) | conforme |
| Arrêt puis réanimation | FC CRITIQUE haute (2,8 s) puis basse (7,8 s, 0 bpm), FR et SpO2 CRITIQUES, PA CRITIQUE ; asystolie fermée à la reprise du massage, FR fermée après 100 s | conforme |
| Fin de vie (13 min) | 13 alertes : FR, FC, PA, SpO2 avertissements puis critiques, puis asystolie, apnée, perte de signal SpO2 | conforme |
| Tachycardie brutale | FC CRITIQUE à 1,8–2,2 s (184 bpm), fermée 68–70 s plus tard (cardioversion à 60 s + retour) | conforme |
| BAV complet | FC CRITIQUE basse à 9,7 s (38 bpm) ; PAS CRITIQUE (88) à la mesure du brassard | conforme |
| Détresse respiratoire | SpO2 CRITIQUE à 19 s (91 %) ; FR CRITIQUE à 21 s ; FC avertissement à 29 s | conforme |
| Choc septique | FR, FC, TEMP (40,2 °C, CRITIQUE), PAS/PAD CRITIQUES à 242 s | conforme |
| Hémorragie interne | FC d'abord (avertissement à 174 s), FR, puis SpO2 ; FC CRITIQUE au-delà de 150 | conforme |
| Crise hypertensive | PAS 188 et PAD 124 CRITIQUES dès la mesure du brassard (62 s) | conforme |
| Dégradation lente (30 min) | une alerte par paramètre, sans réouverture : FR à 11 min, SpO2 à 17 min, FC à 17 min, TEMP à 20 min, PA à 25 min | conforme |
| Oxymètre déplacé | **aucune alerte** | conforme |
| Patient qui bouge | **aucune alerte** (passage 1 : une alerte FR, voir correction 2) | conforme après correction |
| Électrode décollée | **aucune alerte** | conforme |
| Valeur qui oscille autour du seuil | **une seule** alerte FC, ouverte pendant les oscillations 98–102, fermée après le retour à 90 | conforme |
| Artefacts répétés (2 min) | **aucune alerte** | conforme |
| Brassard mal posé | PAS CRITIQUE (188) levée tout de suite et fermée 1,1–1,5 s après : limite connue (PA confirmée en une mesure, D-18) | conforme (limite assumée) |
| Oxymètre débranché | SpO2 SIGNAL_PERDU, fermé au rebranchement (61 s) | conforme |
| Micro-coupure réseau 4 s | **aucune alerte** | conforme |
| Coupure réseau 45 s | SIGNAL_PERDU FC, SpO2 et FR, fermés à la reconnexion ; rien sur PA et TEMP | conforme |
| Appareil figé | SIGNAL_PERDU FC, SpO2, FR ; `deconnexionsInactivite` +1 ; fermés à la reprise | conforme |
| Capteur défectueux | **aucune alerte** ; `mesuresInvraisemblables` +5 (joué seul) | conforme |
| Horloge déréglée | 140 mesures refusées ; SIGNAL_PERDU FC, SpO2, FR, fermés à la remise à l'heure | conforme |
| Trames corrompues | **aucune alerte** ; `lignesRejetees` +5 | conforme |
| Usurpation de patient | **aucune alerte** ; `incoherencesPatient` +2 | conforme |
| Usurpation d'appareil | **aucune alerte** ; `usurpationsRefusees` +2 | conforme |
| Inondation (300 mesures) | **aucune alerte** ; `mesuresLimitees` +286 (14 passées : le seau de 20/s) | conforme |

(Afflux, patients stables et instables sont des outils de démonstration et de réglage, pas des essais.)

## Corrections trouvées par ces essais

1. **Les patients « stables » du simulateur sonnaient** (D-22, `PatientsStablesTest`). Des alertes SpO2 et FR
   apparaissaient sans aucune anomalie injectée. Mesuré sur 2000 patients simulés pendant 1 h, avec les règles du
   poste : SpO2 **6,7** alertes par patient et par heure (valeur de base tirée entre 95 et 99 %, collée au seuil de
   95 %), FR **3,1** (base 13, bruit ±1), PAS 0,07, FC 0,02. Soit plus de 9 000 fausses alertes par heure à 1000
   patients, qui auraient faussé tous les essais de fatigue d'alarme. Nouvelles bases (SpO2 96,5–99, FR 14,5–18,
   PAS 114–128, FC 68–85) : **0,002 au plus**. Piège rencontré au passage : des graines `Random(0)`, `Random(1)`...
   donnent des premiers tirages presque identiques ; le premier calcul tirait la même base pour tous les patients et
   ne voyait rien.
2. **Fenêtre de lecture du script d'essai** : SIGNAL_PERDU est daté de la dernière mesure reçue, jusqu'à 4 s avant le
   lancement pour la FR. Le script filtrait à −1 s et ne voyait pas la perte de la FR ; filtre élargi à −5 s.

Rejouer (passage complet) : `NODE_TLS_REJECT_UNAUTHORIZED=0 node e2e/scenarios-regie.js <mdp infirmier> <mdp admin>` (~32 min).
