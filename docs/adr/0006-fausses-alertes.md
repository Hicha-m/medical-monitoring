# 0006. Règles contre les fausses alertes

- Statut : acceptée
- Date : 2026-12-18
- Exigences : F4, F5, F6, F7

## Contexte
Une alerte levée dès la première valeur hors plage sonne pour un patient qui bouge ou un capteur déplacé, et une
fréquence cardiaque qui oscille entre 99 et 101 ouvre et ferme une alerte chaque seconde. À l'hôpital, cette
« fatigue d'alarme » est un danger connu : les soignants n'écoutent plus, et la vraie alerte se perd.
Inversement, un appareil débranché ne produit aucune valeur, donc aucune alerte.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Alerte immédiate (MVP) | aucun retard | des dizaines de fausses alertes |
| Moyenne glissante | lisse le bruit | retarde aussi les vraies urgences, masque les pics réels |
| Délai de confirmation + hystérésis + gravité | supprime les pics et le clignotement, l'urgence critique reste rapide | quelques secondes de délai sur un avertissement |

## Décision
| Règle | Clé | Défaut |
| --- | --- | --- |
| Hors plage pendant ce délai avant un avertissement | `alertes.delaiConfirmationMs` | 10 s |
| Idem pour une valeur critique | `alertes.delaiConfirmationCritiqueMs` | 3 s |
| Marge à franchir pour fermer (hystérésis) | `alertes.hysteresis.<TYPE>` | 3 bpm pour la FC |
| Retour durable avant fermeture | `alertes.delaiRetourMs` | 5 s |
| Seuils critiques | `seuil.<TYPE>.critiqueMin/Max` | 40 / 150 bpm |
| Alerte technique sans mesure | `alertes.delaiPerteSignalMs` | 10 s |

L'alerte garde comme début l'instant où l'épisode a commencé. Un avertissement qui devient critique est aggravé sans
nouveau délai. `SIGNAL_PERDU` est levée côté serveur par une veille d'une seconde, enregistrée et diffusée même sans
navigateur ouvert. Toutes les clés à 0 redonnent le comportement du MVP.

## Conséquences
- Un avertissement apparaît 10 s après le début de l'épisode, une urgence critique 3 s après.
- Les valeurs par défaut sont à faire valider ([origine de chacune](../seuils.md)) ; elles sont dans la configuration, pas dans le code.
- L'acquittement (ADR 0012) et la relance si personne ne répond ([ADR 0023](0023-alarme-sonore-escalade.md)) ont suivi.

## Mesures
`FaussesAlertesTest.comparaisonSansEtAvecRegles` : 10 minutes de FC bruitée autour de 100 bpm (graine fixe).
Plus de 50 alertes sans les règles, 3 au plus avec.
