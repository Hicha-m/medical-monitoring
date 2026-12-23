# 0022. Sauvegardes chiffrées et vérifiées, supervision externe

- Statut : acceptée
- Date : 2026-12-22
- Exigences concernées : N10 ; menaces B2, D4, D5

## Contexte
Le poste est un programme unique sur une seule machine (ADR 0002) : c'est un point de défaillance unique. Il faut pouvoir
repartir après un sinistre, et savoir qu'il est tombé sans attendre qu'un soignant s'en aperçoive.

## Options étudiées
| Question | Options | Choix |
| --- | --- | --- |
| Sauvegarde | `pg_dump` quotidien / archivage continu (WAL, pgBackRest) / réplique | `pg_dump` : une commande, 24 h de perte au pire ; le reste est la suite logique pour un vrai service |
| Chiffrement | aucun / openssl enc / **gpg symétrique** | gpg : contrôle d'intégrité inclus, présent dans l'image PostgreSQL, déchiffrable partout |
| Preuve | vérifier que le fichier existe / **restaurer à chaque fois** | une sauvegarde jamais restaurée n'est pas une sauvegarde |
| Qui surveille | le poste lui-même / **une autre machine** | un poste éteint ne peut pas prévenir |

## Décision
- `docker/sauvegarde.sh`, chaque jour : dump chiffré à la volée, plus les comptes, la clé des identités et les
  certificats. Il est restauré dans une base temporaire et le nombre de lignes de chaque table est comparé à celui
  compté **dans la même photo** de la base. Il ne devient visible qu'après ce contrôle ; les 14 dernières sont gardées.
- Restaurer renomme la base en place au lieu de la supprimer.
- `/api/sante` donne `statut` (OK, DEGRADE, PANNE), les `problemes` et l'âge de la sauvegarde ; HTTP 503 en cas de panne.
- `.github/workflows/supervision.yml` l'interroge toutes les 30 min et ouvre un ticket. Depuis le 23/12/2026, une autre machine le fait toutes
  les 5 min avec le même script (GitHub saute des exécutions, voir [supervision.md](../supervision.md)).

## Conséquences
- Perte maximale : 24 h de données (RPO). Remise en service : quelques minutes, à la main (RTO).
- **Les sauvegardes restent sur le serveur tant qu'on ne les copie pas ailleurs** (docs/deploiement.md, section 6).
- 5 min de délai de détection (30 min ou plus par GitHub seul) : pour descendre à une minute, brancher un service dédié sur la même adresse.
- Poste unique : s'il tombe, il ne reste que les alarmes des moniteurs de chevet d'un vrai service. Un poste de secours demanderait
  une réplique PostgreSQL et des appareils qui connaissent deux adresses.

## Mesures
`scripts/essai-exploitation.sh` : base et clé effacées, puis restaurées, mêmes patients. Mauvais mot de passe et fichier
modifié d'un octet : refusés.
