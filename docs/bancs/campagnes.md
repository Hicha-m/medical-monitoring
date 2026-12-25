# Campagnes MET-01 à MET-12

Étapes 11 à 14 des consignes. Date : 2026-12-23. Résultats bruts : [charge.csv](charge.csv) (lignes `dev-…`) et
[pannes/](pannes/) (un relevé toutes les 0,5 s).

## Conditions
- Machine : conteneur de 4 cœurs et 15 Go, Linux 6.18, Java 21, PostgreSQL 16 sur la même machine. L'injecteur aussi : les latences ne comptent aucun
  réseau réel, et l'horloge est la même partout.
- **1 000 patients est l'objectif choisi par l'équipe, pas une charge clinique de référence.** Un moniteur envoie 6 paramètres (FC et SpO2 chaque
  seconde, FR toutes les 4 s, tension toutes les 30 s, température chaque minute), soit 2,3 mesures/s par patient.
- Paliers : 15 s de chauffe exclues, puis 40 s mesurées, base vidée avant chaque essai, deux passages.
- `base` = `main` avant l'[ADR 0028](../adr/0028-ordre-des-mesures-et-transferts.md), `branche` = après. Seule différence : le code.

## Montée en charge (MET-01, MET-02, MET-03), un écran ouvert
| Appareils | Version | Reçues/s | Écrites/s | p95 | p99 | Maximum | CPU | Mémoire max |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 100 | base | 230 / 230 | 230 / 230 | 1 / 1 ms | 2 / 1 ms | 4 / 4 ms | 1,9 / 2,0 % | 59 / 76 Mo |
| 100 | branche | 230 / 230 | 229 / 230 | 1 / 1 ms | 1 / 1 ms | 6 / 5 ms | 1,7 / 1,9 % | 67 / 69 Mo |
| 1 000 | base | 2 303 / 2 300 | 2 308 / 2 303 | 1 / 1 ms | 1 / 1 ms | 6 / 10 ms | 4,2 / 4,7 % | 226 / 183 Mo |
| 1 000 | branche | 2 301 / 2 302 | 2 302 / 2 308 | 1 / 1 ms | 1 / 1 ms | 9 / 9 ms | 4,6 / 4,6 % | 239 / 219 Mo |
| 5 000 | base | 11 504 / 11 505 | 11 499 / 11 500 | écran perdu ×2 | — | — | 13,0 / 13,0 % | 544 / 533 Mo |
| 5 000 | branche | 11 509 / 11 517 | 11 513 / 11 522 | écran perdu / 1 ms | — / 2 ms | — / 24 ms | 13,6 / 17,9 % | 520 / 512 Mo |

(Premier passage / second passage. Aucune mesure abandonnée.)

- **Contrôler l'ordre et les doublons ne coûte rien de mesurable** jusqu'à 1 000 appareils : les écarts entre versions sont du même ordre
  que ceux entre deux passages.
- **Premier composant limité : l'écran, pas le serveur.** À 5 000 appareils, trois essais sur quatre ont vu le poste
  déconnecter l'écran, jugé trop lent (file pleine), avant la fenêtre mesurée. Le défaut existait avant ce travail. La réception et l'écriture tiennent.
  Un vrai navigateur se reconnecte seul, la sonde non : on ne sait donc pas ce qu'un soignant verrait à cette charge.

## Alarmes et pannes à 1 000 patients (MET-06, 07, 08, 10)
Vrai simulateur, vraie connexion TLS mutuelle, certificat commun aux moniteurs. Script : `e2e/campagne-pannes.js`.

| Campagne | Mesure | Résultat |
| --- | --- | --- |
| MET-10, FC à 200 pour tous | alertes critiques ouvertes, à l'écran et en base | 1 000 et 1 000 pour 1 000 patients |
| | toutes lisibles après la commande (délai de confirmation compris) | 4,9 s |
| | double alerte, mauvais patient ou mauvaise chambre | 0 |
| | toutes fermées après le retour à la normale | 7,1 s |
| MET-06, réseau coupé 20 s | patients signalés « signal perdu » | 997 sur 997 |
| | tous reconnectés, puis plus de perte de signal sur la FC | 1,5 s, puis 0,7 s |
| | doublons, mesures en retard, mauvais patient | 0 |
| | mesures perdues comptées (essai du 2026-12-24, protocole v2) | 43 764, soit 18,8 s de débit normal ; 0 en 30 s sans incident |
| MET-08, base arrêtée 30 s | mesures reçues sans base / abandonnées | 69 884 / 0 |
| | retard écrit après la reprise | 2,2 s |
| MET-07, poste redémarré | arrêt propre / le poste répond / tous les moniteurs reconnectés | 0,4 s / 1,2 s / 6,8 s de plus |
| | séjours avant et après | 997 et 997 |

Trois patients sont sortis normalement pendant l'essai. Un passage précédent, le même jour, a donné des valeurs proches pour MET-10. Au démarrage, 158 mesures sont comptées
en double : le simulateur a envoyé deux valeurs du même paramètre dans la même milliseconde.

## Courbes ECG et pouls (MET-09, D-45)
1 000 patients, 25 s par essai, sans TLS mutuel ni connexion, 4 cœurs. Latence d'une mesure, du moniteur à l'écran.

| Un morceau toutes les | p95 | p99 | max | CPU | Mémoire |
| --- | --- | --- | --- | --- | --- |
| sans courbes | 1 ms | 1 ms | 7 ms | 6,1 % | 175 Mo |
| 512 ms | 1 ms | 1 ms | 14 ms | 9,7 % | 205 Mo |
| **256 ms (retenu)** | 1 ms | 1 ms | 16 ms | 11,3 % | 237 Mo |
| 128 ms | 1 ms | 3 ms | 19 ms | 16,1 % | 239 Mo |

Les courbes de 1 000 moniteurs arrivent au poste ; un écran ne reçoit que celles du dossier ouvert.

## Longue durée et sécurité sous charge (MET-05, MET-12)
24 h à plus de 1 000 patients, avec des accès interdits tentés 10 minutes par heure : 212 millions de mesures reçues, aucune
abandonnée, p99 de 1 ms, mémoire stable, aucun accès interdit accepté. Détail, limites et défauts trouvés :
[longue-duree.md](longue-duree.md).

## Pourquoi ne pas viser 5 000 patients
L'objectif est de 1 000. Personne ne surveille 5 000 patients sur un écran : à cette taille, un hôpital a plusieurs services, chacun avec
son poste. L'essai à 5 000 appareils sert seulement à montrer que la réception et l'écriture ont de la marge au-dessus de l'objectif. Sa
limite connue est l'écran (plus haut) ; rien n'est développé pour la repousser.

## Ce qui n'est pas mesuré
| Campagne | Pourquoi |
| --- | --- |
| MET-04 Pic d'activité | couvert en partie : 1 000 moniteurs branchés en 3,5 s et 1 000 alarmes à la fois |
| MET-11 Plusieurs services | une seule centrale |

- Les mesures émises **pendant** une coupure réseau sont perdues : le moniteur simulé ne les garde pas. Le poste les compte grâce aux numéros
  de séquence ([ADR 0032](../adr/0032-numero-de-sequence.md)), sauf celles d'un redémarrage du poste.
- Ces chiffres décrivent le logiciel sur cette machine. Ils ne disent rien d'un usage clinique.

## Suite proposée, par priorité
1. ~~MET-05 : 24 h à 1 000 patients, mémoire et taille de la base relevées.~~ Fait le 2026-12-25, [longue-duree.md](longue-duree.md).
2. ~~Numéro de séquence dans le protocole (v2), pour compter les pertes.~~ Fait le 2026-12-24, ADR 0032.

## Rejouer
```bash
scripts/banc-charge.sh essai 1000 1000 web.connexion=desactivee reception.certificatClient=desactive
NODE_TLS_REJECT_UNAUTHORIZED=0 node e2e/campagne-pannes.js 1000    # environ 3 min ; arrête PostgreSQL 30 s
```
