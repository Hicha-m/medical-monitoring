# 0018. Quelles données garder, et combien de temps : blocs, contexte des alertes, bilans de séjour

- Statut : acceptée (validée par hicham le 2026-12-19)
- Date : 2026-12-19
- Exigences : hicham : « questionner l'importance de la donnée : est-ce nécessaire de stocker ? L'affichage est le
  principal, puis vient le stockage pour avoir un historique ou faire des analyses approfondies » ; garder à long
  terme un bilan du patient dont le grain dépend de la durée du séjour ; garder les alertes.

## La question posée à chaque donnée : à quoi sert-elle ?
| Usage | Donnée nécessaire | Où | Combien de temps |
| --- | --- | --- | --- |
| Surveiller en direct | dernière valeur, courbe de quelques minutes | mémoire du poste, flux SSE | jamais en base pour l'affichage |
| Revoir les dernières heures d'un patient présent | chaque mesure | `mesure_bloc` | tout le séjour, puis 48 h, dans `limiteBrutes` |
| Comprendre une alerte (même des mois après) | toutes les mesures du patient 5 min avant et après | `alerte_contexte` | à vie |
| Tendance sur des jours | min / max / moyenne par minute puis par heure | `mesure_minute`, `mesure_heure` | dans `limiteTotale` |
| Dossier du patient, analyses | bilan de séjour : ≈ 200 points par paramètre + alertes | `bilan_sejour`, `alerte` | à vie |
| Traçabilité | alertes, acquittements, séjours, audit | tables dédiées | à vie |

## Décision 1 : ranger les mesures par blocs d'une minute
Un moniteur envoie à rythme régulier : une ligne par mesure répétait 140 fois par minute le patient, le type et
l'en-tête de ligne. On range maintenant **une ligne par patient, paramètre et minute**, les mesures à la suite :
décalage depuis le début de la minute (dixièmes de seconde) et valeur (dixièmes), deux entiers de 16 bits, soit
**4 octets par mesure** (`BlocMesures`). Les mesures attendent 2 à 3 minutes dans `mesure` (une ligne chacune), puis
la conservation les prend toutes d'un coup (`DELETE … RETURNING`, aucune mesure perdue même si elle arrive pendant
ce temps), écrit leurs blocs et leurs résumés par minute dans la même transaction.

Pertes acceptées : valeur au dixième (FC 72,0 ; T° 37,2 ; SpO2 97,4), heure au dixième de seconde.

## Décision 2 : contexte des alertes et bilans gardés à vie
- **Contexte** : 9 minutes après le début d'une alerte, les blocs de tous les paramètres du patient, de 5 min avant
  à 5 min après, sont copiés dans `alerte_contexte` (≈ 4 à 6 Ko par alerte). Bouton « Revoir » du journal.
- **Bilan de séjour** (`BilansSejours`) : quelques minutes après la sortie, pour chaque paramètre, min/max/moyenne
  globaux et une courbe d'au plus 200 points dont le pas s'adapte : 1 min pour 2 h, 10 min pour un jour, 1 h pour
  une semaine, 6 h pour un mois (6 octets par point, ≈ 1,5 Ko par paramètre). Calculé depuis les résumés par
  minute, et par heure quand les minutes ont déjà été supprimées. Vue « Patients sortis ».
- **Détail après la sortie** : 48 h (`conservation.detailApresSortieHeures`), puis supprimé ; un patient jamais admis
  compte comme parti. Le budget `limiteBrutes` peut le supprimer plus tôt.

## Mesures (D-26)

Reproduire : `scripts/banc-blocs.sql` (table jetable, 1000 patients pendant une heure).
PostgreSQL 16, 1000 patients, 1 h, mélange réel des 6 paramètres (140 mesures/patient/minute) :
| Format | Octets par mesure | 1000 patients, 1 jour | Historique 10 min d'un patient |
| --- | --- | --- | --- |
| Une ligne par mesure + B-tree (PR 5) | 212 | 42 Go | 1,5 ms |
| Une ligne compacte, BRIN seul (ADR 0016) | 52 | 10 Go | ≈ 100 ms |
| **Blocs d'une minute, BRIN (ADR 0018)** | **6,5** (151 o par bloc) | **1,3 Go** | **≈ 9 ms** |
SQLite : 141 octets par bloc, 6,1 par mesure. L'historique est plus rapide qu'avant : 60 fois moins de lignes à lire.

Long terme, 1000 lits pendant un an (≈ 60 000 séjours, alertes au rythme mesuré par la régie) :
bilans ≈ 60 000 × 6 × 1,5 Ko ≈ 0,5 Go ; alertes ≈ 200 o chacune ; contextes ≈ 5 Ko par alerte.

## Options écartées
| Option | Pourquoi non |
| --- | --- |
| Ne garder une mesure que si elle change (bande morte) | perte d'information non bornée, gain plus faible que les blocs (les constantes bougent sans cesse d'un battement) |
| Compression générique (gzip des blocs) | gain faible sur 60 valeurs de 4 octets, coût CPU à chaque lecture |
| Bilan à pas fixe (heure ou jour) | 1 point par jour pour un séjour de 2 jours ne montre rien ; 24 × 30 points par heure pour un mois, trop |
| Base séries temporelles | dépendance de plus, hors de l'esprit « Java pur » (ADR 0014) |

## Conséquences
- `NiveauDetail.BRUTES` désigne maintenant les blocs ; les budgets de l'ADR 0016 s'appliquent aux blocs.
- `/api/alertes/contexte`, `/api/sejours/termines`, `/api/sejours/bilan` ; écran : « Revoir » et « Patients sortis ».
- Tests : `LongTermeTest` (SQLite), `PostgresRepositoriesTest.longTermeBlocsContextesPartisEtBilans`, `ConservationTest`.
