# 0037. Deux services : la réanimation adulte et l'USC

- Statut : acceptée (« Deux services, version simple », choisi par hicham le 2026-12-24)
- Date : 2026-12-24
- Exigences : F10, F16

## Contexte
Les consignes de l'équipe prennent la **réanimation adulte polyvalente** comme service de référence depuis le 25 novembre. Le programme,
lui, simulait une **USC** (unité de surveillance continue, ou de soins continus) : elle est arrivée avec les patients simulés, le
19 décembre, sans justification écrite. Et un patient de l'USC qui s'aggravait « partait en réanimation » en quittant
l'écran, au moment où il a le plus besoin d'être surveillé.

Le poste savait déjà distinguer des unités (séjour, recensement du SIH, mouvements). Il manquait un hôpital simulé qui en ait
deux, des maladies de réanimation, et un écran qui les montre.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Garder l'USC seule | rien à faire | ce n'est pas le service de référence |
| Remplacer l'USC par la réanimation | conforme aux consignes | perd 15 maladies et le transfert entre services |
| **Les deux, dans le même poste** | le transfert est réel, l'historique suit | un filtre et un réglage de plus |
| Un poste par service et une supervision commune | proche d'un grand hôpital | bien plus de travail ; écarté par hicham |

## Décision
- **Lits** : `simulateur.reanimation.partDesLits` (0,4) des lits sont en réanimation, les derniers numéros. 0 redonne l'USC seule. Les
  numéros de chambre restent uniques dans tout l'hôpital.
- **Maladies** : sept de réanimation (choc septique, SDRA, suites d'arrêt cardiaque, choc cardiogénique, traumatisme crânien grave, BPCO
  ventilée, intoxication avec coma). Origine de leurs seuils : [seuils.md](../seuils.md).
- **Transfert** : après 20 minutes d'aggravation, le patient va dans un lit de réanimation. Même séjour, mêmes alertes, mêmes courbes ;
  nouveau lit, nouveau moniteur, nouveau médecin. Il garde les seuils de sa maladie, et ses constantes reviennent en 15 minutes.
- **Réanimation pleine** : un lit est gardé libre pour l'USC (`simulateur.reanimation.litsReserves`). S'il est pris, le patient attend dans
  son lit d'USC, **toujours surveillé**. Après 40 minutes, il part vers une réanimation extérieure.
- **Écran** : choix « Les deux services / Réanimation / USC », gardé par le navigateur. Il filtre les patients, le journal, les sortis et les
  moniteurs. **Les alertes en cours, leur son et l'appel du médecin ne sont jamais filtrés** : un filtre oublié ne doit pas
  cacher une alarme. Un patient non identifié, dont le service est inconnu, est toujours affiché.
- **Recensement du SIH** : il ouvre les recensements de tous les services avant la première admission et les ferme après la dernière. Sinon,
  un patient transféré pendant une coupure serait clos dans l'ancien service avant d'être vu dans le nouveau.

## Conséquences
- Les seuils du service (ADR 0027) sont les mêmes pour les deux ; les droits aussi. Régler chaque service à part n'est pas demandé.
- Pas de pression moyenne ni de CO₂ expiré, que surveille une vraie réanimation : non demandés. L'objectif de pression moyenne du choc est
  traduit en systolique et diastolique.
- Le retour de la réanimation vers l'USC ne se fait que depuis la régie (« Vers l'USC »).
- Les durées (20, 15 et 40 minutes) et les risques de décès sont des choix de l'équipe, pas des chiffres sourcés.
- `simulateur.unite` disparaît.

## Tests
`HopitalSimuleTest` (deux services pendant un mois accéléré, lit gardé, transfert, réanimation pleine), `RegistreSejoursTest` (transfert perdu
pendant une coupure, transfert refusé), `PathologiesStablesTest` (moins d'une alerte pour 100 patients stables par heure, pour chaque maladie),
étape 14 quater de `e2e/parcours.js` sur le vrai poste. D-47.
