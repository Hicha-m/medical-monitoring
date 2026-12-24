# 0032. Numéro de séquence dans chaque message

- Statut : acceptée (demandée par hicham le 2026-12-24, à relire par l'équipe avec la PR)
- Date : 2026-12-24
- Exigences concernées : F3, N4 ; complète l'[ADR 0028](0028-ordre-des-mesures-et-transferts.md)

## Contexte
Après une coupure, le poste savait que le signal avait manqué, mais pas **combien** de mesures étaient perdues. L'heure de
mesure ne suffit pas : chaque paramètre a sa propre fréquence, et un capteur débranché laisse le même vide qu'une perte.

## Options étudiées
| Question | Options | Choix |
| --- | --- | --- |
| Un compteur pour quoi ? | par paramètre / **par moniteur** | Un seul nombre à suivre ; le paramètre perdu n'est pas connu, on ne sait que le nombre |
| Jusqu'où va-t-il ? | 16 bits (65 535, soit 8 h) / **2 147 483 647** / 64 bits | Environ 30 ans à 2,3 mesures/s, 3,4 ans au débit maximal accepté (20/s) ; entre sans risque dans un `int` |
| Et après le maximum ? | arrêt / **retour à 1** | Le poste calcule l'écart modulo le maximum : le retour à 1 n'est pas compté comme une perte |
| Moniteur redémarré | mémoriser le numéro sur disque / deviner d'après un retour en arrière / **envoyer aussi l'heure d'allumage** | Sans elle, « 5000 puis 1 » serait ambigu. Un moniteur redémarré repart de 1 avec une nouvelle heure d'allumage |
| Reconnexion | repartir de 1 / **continuer** | C'est le trou laissé par la coupure qui donne le nombre de pertes |
| Où garder le compte | en base, avec chaque mesure / **en mémoire** | Pas de place en plus par mesure ni de migration |

## Décision
- Protocole v2 : `MESURE|v2|…|horodatage|demarrage|sequence`. La v1 reste lue ; ses pertes ne sont pas comptées.
- Moniteur simulé : pendant une coupure il continue de mesurer et de numéroter, sans garder les valeurs. Un capteur
  débranché, un appareil figé ou un lit vide ne consomment pas de numéro : rien n'a été mesuré, donc rien n'est perdu.
- Poste (`SuiviSequences`) : un trou de *n* numéros = *n* mesures perdues. Un message arrivé puis refusé (débit, valeur
  impossible) garde son propre compteur et n'est pas « perdu ». Un numéro déjà passé est ignoré.
- Affichage : dans la vue d'un patient (« 20 mesures perdues (10,4 %), dernière perte à … »), dans la vue « Moniteurs », dans la
  liste des appareils de l'administration, et en total dans `/api/sante` (`mesuresPerdues`). Le compte d'un patient repart de zéro quand un autre
  patient est branché sur le moniteur.

## Conséquences
- Les mesures perdues sont comptées, pas récupérées : le renvoi après coupure n'est pas fait.
- Le nombre n'est connu qu'au retour du moniteur. Pendant la coupure, c'est l'alerte « signal perdu » qui prévient.
- Les comptes repartent de zéro au redémarrage du **poste** : les mesures manquées pendant ce redémarrage ne sont pas comptées.
- Les numéros ne sont pas un contrôle de sécurité : l'identité du moniteur reste prouvée par son certificat.

## Mesures
`SuiviSequencesTest` (trous, retour à 1, redémarrage, changement de patient), `AppareilSimuleTest`, DEV-07 de
`RecetteDevTest` (7 numéros sautés, 7 pertes affichées). À 1 000 patients : [bancs/campagnes.md](../bancs/campagnes.md). D-43.
