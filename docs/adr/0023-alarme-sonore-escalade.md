# 0023. Alarme sonore, et escalade quand personne ne répond

- Statut : acceptée
- Date : 2026-12-22
- Exigences : hicham : « alarme sonore et escalade si non acquittée » ; ne pas créer de fatigue d'alarme (ADR 0006)

## Contexte
Une alerte ne se voyait que si quelqu'un regardait l'écran, et rien ne changeait si personne ne réagissait. Mais un
son mal dosé fait l'inverse de ce qu'on cherche : une équipe qui entend sonner sans arrêt finit par couper le son.

## Options étudiées
| Question | Options | Choix |
| --- | --- | --- |
| Où vit l'escalade ? | dans chaque navigateur / **sur le poste** | Le poste : un seul compteur pour tous les écrans, qui continue écran éteint et reste au journal d'audit |
| D'où compter le délai ? | de la valeur anormale / **du moment où le poste a annoncé l'alerte** | On ne reproche pas à l'équipe le délai de confirmation ; après un redémarrage, on repart du début de l'alerte |
| Qu'est-ce qui sonne ? | chaque alerte pour son compte / **un seul motif, celui de l'alerte la plus grave** | Dix alertes ne font pas dix sons superposés |
| Comment produire le son ? | fichiers audio / **Web Audio** | Aucun fichier à charger, compatible avec la CSP, motif modifiable |
| Qui prévenir au 2ᵉ niveau ? | SMS, téléphone, bip / **les écrans des médecins connectés** | Aucun service externe : le projet est une simulation locale |

## Décision
**Escalade** (`traitement/Escalade`), vérifiée chaque seconde par le poste, arrêtée par l'acquittement ou la fin de l'alerte :

| Gravité | Rappel (niveau 1) | Médecin (niveau 2) |
| --- | --- | --- |
| critique | 60 s | 180 s |
| avertissement | 300 s | 900 s |

Délais réglables (`escalade.<gravité>.rappelSecondes`, `medecinSecondes`), 0 désactive un niveau. Chaque passage est
envoyé aux écrans (événement SSE `escalade`) et noté au journal d'audit (`ESCALADE`, par « système »). Au niveau 2, un
bandeau rouge apparaît partout ; sur l'écran d'un médecin il dit « Vous êtes appelé ».

**Son** (`web/alarme.js`), inspiré des priorités de l'IEC 60601-1-8 (dix impulsions pour la priorité haute, trois pour
la moyenne, une ou deux pour la basse) :

| Situation | Motif | Répétition |
| --- | --- | --- |
| alerte critique non acquittée | 10 impulsions | toutes les 10 s, 5 s après le rappel |
| avertissement non acquitté | 3 impulsions | une seule fois ; toutes les 15 s après le rappel |
| perte de signal | 2 impulsions graves | une seule fois ; toutes les 30 s après le rappel |

Acquitter coupe le son sur tous les écrans. « Couper le son » dure 2 minutes au plus, et une nouvelle alerte critique
le rétablit : on ne peut pas oublier une alarme coupée.

## Conséquences
- Les délais sont des **valeurs de départ choisies par nous**, pas des valeurs cliniques validées : un service les fixerait.
- Nous nous inspirons de la norme, nous ne la respectons pas : le niveau sonore dépend des haut-parleurs du poste et
  nos fréquences et espacements n'ont pas été mesurés avec un appareil.
- Un navigateur interdit le son avant le premier geste sur la page : le bouton le signale, le premier clic débloque.
- Écran déconnecté : l'indicateur passe au rouge mais rien ne sonne, puisque plus rien n'arrive. Après un redémarrage du
  poste, l'écran revient à la page de connexion (avant, il restait figé : défaut trouvé par `e2e/parcours.js`).
- Personne n'est joint hors du poste. L'événement `Escalade.Evenement` est l'endroit où brancher un bip ou un DECT.

## Mesures
`EscaladeTest` (9 cas : un seul passage par niveau, acquittement, aggravation, base en panne, redémarrage), D-33.
`e2e/parcours.js`, délais de la démonstration (20 s et 45 s) : rappel après 21 s et médecin après 46 à 47 s, deux lignes
au journal d'audit, silence sur l'autre écran après l'acquittement.
