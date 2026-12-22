# 0027. Seuils d'alerte de tout le service, réglables à l'écran

- Statut : acceptée
- Date : 2026-12-22
- Exigences : hicham : régler les seuils « globalement puis en détail par personne »

## Contexte
L'[ADR 0025](0025-seuils-reglables.md) permet de régler les seuils d'un patient. Ceux de tout le service restaient dans
`config.properties` : il fallait accéder à la machine et redémarrer le poste.

## Options étudiées
| Question | Options | Choix |
| --- | --- | --- |
| Que remplace un seuil du service ? | tous les seuils / **la valeur de la configuration seulement** | Les seuils d'une maladie et ceux réglés pour un patient sont des décisions plus précises : ils restent |
| Qui règle ? | l'administrateur / **le médecin** | Décision médicale ; même droit `REGLER_SEUILS` |
| Où l'enregistrer ? | réécrire `config.properties` / une nouvelle table / **`reglage_seuil`, séjour `*`** | Même forme et mêmes contrôles ; un identifiant du SIH ne peut pas contenir `*` |
| Prévenir les écrans | un événement « sejour » par patient / **un seul événement « seuils »** | À 1 000 patients, chaque écran recevrait des Mo d'un coup ; il relit `/api/sejours` une fois |

## Décision
Ordre, du plus général au plus précis : configuration, service, pathologie, patient. Une pathologie qui ne fixe qu'une
partie des limites (« FC jusqu'à 110 ») prend les autres dans les seuils du service.

- `GET /api/seuils/service` : seuils en vigueur, valeurs de la configuration, auteur de chaque réglage.
- `GET /api/seuils/service/effet` : sans rien enregistrer, combien de patients changent de seuil, combien gardent celui de
  leur maladie ou leur réglage, combien ont une valeur hors plage avant et après. La page n'autorise l'enregistrement
  qu'après avoir affiché cette réponse.
- `POST /api/seuils/service/regler` : mêmes contrôles que pour un patient, noté `REGLAGE_SEUIL` au journal d'audit.
  Remettre la valeur de la configuration efface le réglage.

Base en panne : le réglage est refusé. Si elle est en panne au démarrage, les seuils de la configuration s'appliquent et
ceux du service sont relus à l'admission suivante.

## Conséquences
- Un changement touche beaucoup de patients à la fois : c'est pourquoi l'effet est montré avant, mais aucune deuxième
  validation n'est demandée.
- Modifier `config.properties` ne change plus un paramètre réglé à l'écran, tant qu'il n'est pas remis à l'origine.
- Le bilan d'un séjour terminé utilise les seuils actuels du service, pas ceux de l'époque.
- La régie, programme séparé, continue d'afficher les seuils de la configuration et de la pathologie.
- Les seuils de chaque maladie restent dans le code (`Pathologie.java`).

## Mesures
`RegistreSejoursTest` (priorité, effet annoncé, redémarrage, refus, base en panne), `RolesTest` (droits, audit), étape
11 ter de `e2e/parcours.js` (le nombre annoncé est comparé au nombre réel). D-38.
