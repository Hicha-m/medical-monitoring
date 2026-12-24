# 0035. Courbes ECG et pouls : en direct, à la demande, jamais enregistrées

- Statut : acceptée (demande de hicham, 2026-12-24)
- Date : 2026-12-24
- Exigences : F17, N1, N4 ; F-07 et MET-09 des consignes

## Contexte
Un moniteur réel montre l'ECG et l'onde de pouls, pas seulement des chiffres. Une courbe pèse bien plus qu'une mesure : 125 points
par seconde pour l'ECG, 62,5 pour le pouls, contre 2,3 mesures par seconde et par patient. Avec 1000 patients, elle ne doit ni
retarder les valeurs et les alertes, ni remplir la base (budget total de 2 Go).

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Tout diffuser à tous les écrans | simple | ≈ 0,8 Mo/s par écran à 1000 patients, pour une seule courbe regardée |
| Enregistrer les courbes | relecture après coup | ≈ 16 Go par jour à 1000 patients, 8 fois le budget de la base |
| Les calculer dans le navigateur | aucun réseau | ce n'est plus une donnée du moniteur : un tracé s'afficherait appareil débranché |
| **Tout recevoir, n'envoyer que le dossier ouvert, ne rien écrire** | un écran ne reçoit que ce qu'il montre ; base inchangée | pas de relecture |

## Décision
- Le moniteur simulé envoie un morceau de chaque courbe toutes les 256 ms, sur sa connexion TLS (message `ONDE`,
  [protocole.md](../protocole.md)). Mêmes contrôles qu'une mesure : certificat, horloge, appareil attaché au patient, débit.
- Le poste garde les 8 dernières secondes en mémoire (tracé immédiat à l'ouverture) et envoie la suite par un flux SSE propre au
  dossier, `/api/ondes?patient=`, séparé du flux des mesures et des alertes.
- Tracé en balayage de 6 s. Un morceau perdu laisse un trou visible : la courbe n'est jamais complétée.
- Le simulateur calcule l'ECG comme une somme de gaussiennes (ondes P, Q, R, S, T), selon le modèle ECGSYN (McSharry et al., 2003),
  calé sur la fréquence cardiaque du patient. Le pouls suit le QRS de 0,2 s. Arrêt cardiaque : tracé plat. Fibrillation atriale :
  battements irréguliers, sans onde P. Électrode ECG débranchée : l'ECG s'arrête, le pouls continue.

## Conséquences
- Les alertes viennent toujours des mesures, jamais de la courbe : le poste n'analyse pas le rythme.
- La fibrillation ventriculaire n'est pas dessinée : elle apparaît comme une tachycardie.
- Une seule dérivation, signal simulé, sans valeur diagnostique.
- `simulateur.ondes.periodeMs=0` coupe les courbes.

## Mesures
D-45 : à 1000 patients, latence p99 des mesures inchangée (1 ms), CPU de 6,1 à 11,3 %. Essais `ondes-*` de
[`bancs/charge.csv`](../bancs/charge.csv).
