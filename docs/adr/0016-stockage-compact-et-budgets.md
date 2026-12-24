# 0016. Stockage compact et budgets de place réglables (brutes 1 Go, total 2 Go)

- Statut : acceptée (remplace la partie « durées » de l'ADR 0014) ; format des mesures brutes et `mesuresBrutesHeures` (0 maintenant : le détail suit le séjour) remplacés par l'ADR 0018
- Date : 2026-12-19
- Exigences : stocker les données en base (consigne) ; demande de hicham : « optimiser la donnée qu'on stocke, c'est
  beaucoup trop pour rien », limite réglable « de préférence 1 Go maximum », traiter les plus anciennes au-delà, et
  supprimer si le total dépasse 2 Go.

## Contexte
Avec l'ADR 0014, une mesure coûtait **212 octets** (identifiant, appareil, chambre, type en texte, double, index
B-tree sur patient/type/heure), soit 42 Go par jour à 1000 patients. Les durées de conservation (24 h, 30 j) ne
bornaient pas la place : un patient de plus, ou un paramètre plus fréquent, et le disque se remplit quand même.

## Ce qui a été retiré de chaque ligne, et pourquoi
| Colonne / index | Octets | Pourquoi on peut s'en passer |
| --- | --- | --- |
| `id bigint` | 8 | personne ne relit une mesure par son numéro ; la purge vise `ctid` (PG) ou `rowid` (SQLite) |
| `appareil_id`, `chambre` | ≈ 16 | retrouvables : le séjour (ADR 0017) dit quel appareil et quelle chambre à chaque instant |
| `type` texte → `SMALLINT` | ≈ 18 | code stable (`TypeParametre.code()`), table `type_parametre` pour les libellés |
| `valeur double` → `REAL` | 4 | un capteur ne donne pas 15 chiffres : float = 7 chiffres, l'écran en montre 2 |
| index B-tree (patient, type, heure) | **67** | plus gros que la table elle-même ; le BRIN sur l'heure (≈ 0 octet) suffit pour ≤ 10 min |

Ordre des colonnes choisi pour l'alignement PostgreSQL (8, 4, 2 puis texte) : pas d'octets de remplissage.

## Trois niveaux de détail, chacun avec sa place
| Niveau | Table | Octets par ligne (PG, mesuré) | Sert à |
| --- | --- | --- | --- |
| Brutes | `mesure` | **52** (212 avant) | direct, détail des 10 dernières minutes |
| Résumé minute | `mesure_minute` | 122 | tendance 30 min à 6 h |
| Résumé heure | `mesure_heure` (nouveau) | 111 | tendance sur des jours et des semaines |

Le résumé garde min, max, moyenne et nombre : un pic bref reste visible dans le min ou le max, même un an après.
Le résumé horaire est calculé à partir des minutes (moyenne pondérée par le nombre).

## Décision : des budgets, pas seulement des durées
Clés de `config.properties` (`conservation.*`), écrites en clair (`1Go`, `512 Mo`, `1,5Go`) :
- `limiteBrutes=1Go` : au-delà, les mesures brutes les plus anciennes partent (elles sont déjà résumées) ;
- `limiteTotale=2Go` : au-delà, on supprime d'abord les résumés par minute les plus anciens (déjà résumés par heure),
  puis les résumés par heure les plus anciens, puis des brutes en dernier recours ;
- `mesuresBrutesHeures=24` et `agregatsJours=0` (sans limite d'âge) gardent une limite de durée en plus, si voulu.

Quand un budget est dépassé, on redescend à **90 %** du budget (pas juste en dessous) : sinon on purgerait un peu
à chaque tour. La taille est estimée par `lignes × octets par ligne mesurés` (`n_live_tup` sous PG, instantané) et
non par la taille du fichier : après un `DELETE`, PostgreSQL et SQLite réutilisent la place libérée sans rendre le
fichier au système ; la vraie taille sur disque est affichée à part dans `/api/sante` (`octetsSurDisque`).

## Ce que les budgets donnent (2300 mesures/s à 1000 patients, 55/s à 24 patients)
| | 1000 patients | 24 patients (démo) |
| --- | --- | --- |
| Brutes par jour | 10,3 Go | 0,25 Go |
| 1 Go de brutes = | ≈ 2 h 20 de détail | ≈ 4 jours |
| Résumés minute par jour | 1,05 Go | 25 Mo |
| Résumés heure par jour | 16 Mo | 0,4 Mo |
| 2 Go au total = | 2 h de brutes + ≈ 20 h de minutes + ≈ 2 mois d'heures | 4 j de brutes + 40 j de minutes + des années d'heures |

À 1000 patients, 2 Go est donc serré : sur un VPS on montera `limiteBrutes=10Go`, `limiteTotale=20Go` (une ligne
de configuration). La place reste bornée dans tous les cas : c'est ce que demandait la consigne.

## Mesures (D-23)
`scripts/banc-stockage.sql` sur 8,4 M lignes (1 h, 1000 patients) :
| Requête | B-tree | BRIN seul |
| --- | --- | --- |
| Historique 1 minute d'un patient | 1,5 ms | ≈ 10 ms |
| Historique 10 minutes | 1,5 ms | ≈ 100 ms |
| Place de l'index par ligne | 67 o | ≈ 0 o |
Le détail au-delà de 10 minutes lit les résumés (quelques ms). Purge : 140 000 lignes en 199 ms par lots de 5000.

## Conséquences
- Une ligne brute ne dit plus de quel appareil elle vient : l'audit d'appareil passe par le séjour.
- Migration automatique au démarrage : l'ancienne table est renommée `mesure_v1` (rien n'est perdu ; à supprimer
  à la main quand on n'en veut plus).
- Tests : `ConservationTest` (budget brutes, budget total, ordre de suppression, rien supprimé sous le budget).
