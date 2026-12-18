# 0005. Persistance derrière des interfaces, PostgreSQL et SQLite comparés

- Statut : acceptée
- Date : 2026-12-18
- Exigences : F8, F9, N8 ; demande du professeur de comparer par des tests de performance

## Contexte
L'équipe penchait pour PostgreSQL, le professeur demande de comparer avec SQLite avant de choisir.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| PostgreSQL | serveur robuste, écritures concurrentes, partitionnement | un service à installer |
| SQLite | un fichier, rien à installer | un seul écrivain à la fois |
| Mémoire seule | le plus rapide | aucun historique, sert aux démonstrations et aux bancs |

## Décision
Le traitement ne connaît que `MesureRepository` et `AlerteRepository`. Une implémentation JDBC commune, avec un
petit « dialecte » par SGBD, sert PostgreSQL et SQLite ; `db.type` choisit au démarrage. Le choix par défaut suit
les mesures du [tableau de décision](../decisions.md).

## Conséquences
- Changer de base = une ligne de configuration ; les deux schémas SQL restent équivalents.
- Les tests du moteur et du pipeline utilisent des faux en mémoire, sans base.

## Mesures
Voir le [tableau de décision](../decisions.md), D-01 : les deux bases tiennent plus de 15 fois la charge visée.
