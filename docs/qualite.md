# Qualité du code : couverture et failles connues

Deux rapports automatiques. Ils **informent, sans bloquer** : aucun seuil de couverture, et une faille trouvée ne met pas la CI en
échec. Une faille sans correctif publié bloquerait tout le monde sans que personne ne puisse rien y faire.

| Rapport | Outil | Quand | Où le lire |
| --- | --- | --- | --- |
| Couverture des tests | JaCoCo | chaque pull request (`tests.yml`) | résumé de l'exécution ; détail ligne par ligne dans l'artefact « couverture » |
| Failles connues | Grype | chaque lundi, à la demande, et quand une version change (`analyse-failles.yml`) | résumé de l'exécution ; détail dans l'artefact « failles » |

```bash
mvn package -Pcouverture && scripts/couverture.sh   # puis ouvrir target/site/jacoco/index.html
scripts/analyser-failles.sh                         # exige docker et jq
```

## Couverture
Mesure du 2026-12-24 (275 tests, PostgreSQL démarré) : **84 % des lignes et 69 % des branches**, hors `banc` (outils de mesure lancés
à la main).

| Partie | Lignes exécutées | Branches |
| --- | --- | --- |
| Traitement des mesures et alertes (`traitement`) | 96 % | 80 % |
| Admissions et séjours (`admissions`) | 98 % | 83 % |
| Réception TLS (`reception`) | 89 % | 76 % |
| Sécurité (`securite`) | 86 % | 73 % |
| Serveur web (`web`) | 80 % | 61 % |
| Démarrage du programme (`app`) | 60 % | 63 % |

Ce que ce chiffre ne dit pas :
- Une ligne exécutée n'est pas une ligne vérifiée : le pourcentage montre ce qui n'est **pas** testé, pas que le reste est juste.
- Le JavaScript de l'interface n'est pas mesuré. Il est exercé par le parcours `e2e/parcours.js`, lancé à la main.

## Failles connues
Première analyse, le 2026-12-24 :

| Constat | Suite |
| --- | --- |
| Pilote PostgreSQL 42.7.4 : 3 failles élevées, seule dépendance Java touchée | **corrigé** : passage en 42.7.15 |
| Image Java de base, Caddy : failles dans des composants du système, corrigées en amont | nos versions sont déjà les dernières publiées : attendre la prochaine image et changer le numéro |
| PostgreSQL 16.16, cloudflared : failles élevées ou critiques sans correctif publié | rien à installer ; la base n'est exposée sur aucun port (ADR 0029) |

Que faire d'une ligne « À corriger » : si une version plus récente existe, changer son numéro dans `pom.xml`, `Dockerfile` ou
`docker-compose.yml` ; la pull request relance les tests et l'analyse. Une faille listée n'est pas forcément exploitable chez nous :
l'outil compare des numéros de version, il ne regarde pas si le code fautif est utilisé.
