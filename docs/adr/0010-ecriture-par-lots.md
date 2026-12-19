# 0010. Écriture des mesures par lots

- Statut : acceptée
- Date : 2026-12-18
- Exigences : F8, N2, N7

## Contexte
1000 patients à une mesure par seconde font 1000 écritures par seconde. Une requête par mesure, faite dans le thread
de l'appareil, fait attendre la réception sur la base, et une panne de base bloque tout.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Une requête par mesure (MVP) | simple, rien ne se perd en mémoire | un aller-retour par mesure, la base freine la réception |
| File + écrivain dédié qui insère par paquets | une requête pour des centaines de mesures, la réception ne bloque jamais | mesures en mémoire quelques centaines de ms, file à borner |

## Décision
`db.ecriture.mode=lots` : file bornée (`db.lots.capaciteFile`), paquets de `db.lots.taille` mesures ou toutes les
`db.lots.delaiMaxMs`. Si la base est en panne trop longtemps, les mesures les plus anciennes sont abandonnées et
comptées (`/api/sante`). Les alertes ne passent jamais par cette file : elles sont écrites tout de suite.

## Mesures
Voir le [tableau de décision](../decisions.md) (D-04 à D-08).
