# 0014. Conservation des mesures : brutes quelques heures, résumé par minute ensuite

- Statut : remplacée en partie : les durées par des budgets de place ([ADR 0016](0016-stockage-compact-et-budgets.md)), le format des mesures par des blocs ([ADR 0018](0018-donnees-long-terme.md)). Les tailles ci-dessous sont celles de l'époque.
- Date : 2026-12-18
- Exigences : stocker les données en base (consigne) ; tenir 1000 patients ; ne pas saturer la base ; pouvoir
  déployer sur un petit serveur (VPS)

## Contexte
À 1000 patients, le moniteur simulé envoie environ 2 300 mesures par seconde (ADR 0013). Une ligne de la table
`mesure` pèse **212 octets** index compris (mesuré sur 8,4 millions de lignes, `scripts/banc-conservation.sql`) :
environ **42 Go par jour**, plus de 1,2 To par mois. Sans limite, un disque de 100 Go est plein en moins de trois
jours et PostgreSQL s'arrête : plus aucune mesure n'est enregistrée.

Un soignant a besoin du direct, des dernières heures en détail et de la tendance sur plusieurs jours. Il n'a pas
besoin de chaque seconde d'il y a trois semaines.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Tout garder | Simple | Disque plein en 2 à 3 jours |
| Supprimer après N heures | Simple, volume borné | Plus aucune tendance au-delà de N heures |
| **Brutes N heures + résumé par minute (min, max, moyenne, nombre)** | Volume borné, tendance gardée, un pic bref reste visible dans le min ou le max | Une table et une tâche de plus |
| Partitionner `mesure` par jour (PostgreSQL) et supprimer des partitions | Purge instantanée (`DROP`) | Propre à PostgreSQL : casse la couche d'accès commune avec SQLite (ADR 0005) |
| Base spécialisée séries temporelles (TimescaleDB…) | Agrégats continus, compression | Dépendance de plus, hors de l'esprit « Java pur » |

## Décision
Une tâche du programme (`persistance/Conservation`, toutes les 60 s, sur son propre thread) :
1. résume dans `mesure_minute` chaque minute terminée depuis plus de 2 minutes (au-delà du retard toléré de 30 s) ;
2. supprime les mesures brutes plus vieilles que `conservation.mesuresBrutesHeures` (24 h), **par lots de 5000**,
   et jamais une minute pas encore résumée ;
3. supprime les résumés plus vieux que `conservation.agregatsJours` (30 j, 0 = sans limite).

Alertes, acquittements et journal d'audit ne sont jamais purgés. Un index BRIN sur l'horodatage (40 Ko pour
8,4 millions de lignes) sert l'agrégation et la purge sans ralentir l'insertion. `GET /api/tendance` lit les résumés.

## Mesures (D-20)
| Opération | Durée | Comparaison |
| --- | --- | --- |
| Résumer 10 minutes de 1000 patients (1,4 M lignes → 60 000 résumés) | 1,2 s | un tour normal résume 1 minute : ≈ 0,12 s par minute |
| Supprimer une minute de mesures (275 000 lignes en lots de 5000) | 0,55 s | ≈ 500 000 lignes/s, contre 2 300 insérées/s : < 1 % du temps |
| Taille d'un résumé | 184 octets index compris | 6 par patient et par minute : ≈ 1,6 Go/jour à 1000 patients |

Régime stable à 1000 patients : 24 h de brutes (≈ 42 Go) + 30 jours de résumés (≈ 48 Go) ≈ **90 Go**, au lieu de
1,2 To par mois et sans fin. À 100 patients (démo) : ≈ 9 Go.

## Conséquences
- Le volume ne grandit plus avec le temps ; il se règle avec deux clés.
- PostgreSQL ne rend pas l'espace d'un `DELETE` au système, il le réutilise (autovacuum) : le fichier se stabilise
  à sa taille de régime, il ne rétrécit pas.
- Le premier démarrage sur une grosse base existante résume tout l'arriéré, plage de 10 minutes par plage
  de 10 minutes : long, mais sur un thread séparé, sans bloquer la réception.
- À plusieurs mois ou plusieurs milliers de patients, partitionner par jour (option écartée ci-dessus) deviendra
  rentable.
