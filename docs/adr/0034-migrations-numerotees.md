# 0034. Migrations numérotées du schéma

- Statut : acceptée (à relire par l'équipe avec la PR)
- Date : 2026-12-24
- Exigences : N3, N9 ; consignes, étape 3 (données)

## Contexte
Le schéma était un script rejoué à chaque démarrage, écrit en `IF NOT EXISTS`. Il sait ajouter une table ou une colonne, mais
pas changer un type, remplir une colonne ou supprimer une table. Rien ne disait à quelle version était une base, et une erreur
au milieu du script la laissait à moitié modifiée. Une base est déjà en ligne, avec des données et sans numéro.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Garder le script rejouable | rien à changer | limites ci-dessus |
| Flyway ou Liquibase | éprouvés, connus | une dépendance de plus, contraire au choix de l'[ADR 0001](0001-java-sans-framework.md) ; dix fois plus que le besoin |
| **Fichiers SQL numérotés et une classe `Migrations`** | environ 200 lignes, même code pour PostgreSQL et SQLite | à tester nous-mêmes |

## Décision
- Un changement = un fichier `NNN_nom.sql` dans `src/main/resources/sql/postgres/migrations/` **et** `sql/sqlite/migrations/`,
  et une ligne dans `Migrations.LISTE`. Chacun est appliqué une fois, dans l'ordre, et noté dans la table `schema_version`
  (numéro, nom, empreinte, date).
- **001 est le socle** : l'ancien script. C'est le seul écrit en `IF NOT EXISTS`, car il doit aussi compléter une base sans numéro.
- Toutes les migrations en attente passent dans **une seule transaction** : en cas d'erreur, la base n'a pas bougé et le poste ne démarre pas.
- Un verrou empêche deux programmes de migrer en même temps (verrou consultatif PostgreSQL, `BEGIN IMMEDIATE` SQLite).
- Le poste **refuse de démarrer**, sans toucher à la base, si une migration déjà appliquée a été modifiée, ou si la base est plus
  récente que lui.

## Conséquences
- Ajouter un changement : voir [base-de-donnees.md](../base-de-donnees.md#changer-le-schéma). Un fichier déjà livré ne se modifie plus.
- Pas de migration inverse : revenir à un programme plus ancien demande la sauvegarde d'avant la mise à jour.
- Une instruction impossible dans une transaction (`VACUUM`, `CREATE INDEX CONCURRENTLY`) n'a pas sa place dans une migration.

## Mesures
`MigrationsTest`, sur PostgreSQL et SQLite : base neuve ; les **11 versions du schéma livrées depuis le 2026-12-18**, remplies puis
migrées sans perdre une ligne ; échec à la 3e migration ; quatre démarrages simultanés. Essai réel sur PostgreSQL : base remplie par le
programme alors en ligne (commit `1c6d97b`) avec 6 moniteurs simulés, puis démarrage du nouveau : 9 tables comparées ligne à ligne, identiques.
Défaut trouvé et corrigé au passage : une base SQLite du tout premier schéma n'avait pas la colonne `gravite` des alertes.
