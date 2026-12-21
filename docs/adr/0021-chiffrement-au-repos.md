# 0021. Chiffrement au repos : identités dans l'application, disque avec LUKS

- Statut : acceptée
- Date : 2026-12-22
- Exigences concernées : N9 ; RGPD, article 32 ; menaces B1 à B3

## Contexte
Les échanges sont chiffrés, mais la base était lisible par quiconque copie son disque ou une sauvegarde : nom, NIR,
adresse et antécédents en clair.

## Options étudiées
| Option | Protège contre | Limite |
| --- | --- | --- |
| **AES-256-GCM dans le programme**, colonnes nominatives | copie de la base, dump, accès SQL en lecture | la clé est sur la même machine ; pas de recherche SQL par nom |
| `pgcrypto` | copie du disque | la clé passe dans les requêtes SQL et peut finir dans les journaux ; absent de SQLite |
| **LUKS** (disque) | vol du disque, instantané de l'hébergeur | rien contre un accès au système démarré ; mot de passe à chaque redémarrage |
| Chiffrer aussi les mesures | copie de la base | coût sur chaque écriture ; sans identité, une mesure ne désigne personne (seulement un IPP) |

## Décision
1. **Dans l'application, partout** (poste local compris) : nom, prénom, date de naissance (l'année reste en clair), NIR,
   téléphones, adresse, allergies, antécédents, traitement, médecin et proche. Nonce aléatoire par valeur ; l'IPP et la
   colonne sont authentifiés, donc une valeur recopiée d'un dossier à l'autre est refusée.
2. **Sur le serveur, en option** : `scripts/chiffrer-disque.sh` (LUKS2, AES-XTS) pour la base, les clés, les certificats
   et les sauvegardes. Il copie les données sans toucher aux anciens volumes.

La clé est créée au premier lancement (`config/cle-donnees.key`, volume `comptes` en Docker) ou fournie par
`MEDMON_DB_CHIFFREMENT_CLE`. Une base en clair est chiffrée au démarrage, puis la table est réécrite pour effacer les
anciennes lignes. Avec une mauvaise clé, le poste refuse de démarrer.

## Conséquences
- **Clé perdue = identités perdues.** Elle est dans chaque sauvegarde chiffrée (ADR 0022).
- La pathologie et le motif d'un séjour restent en clair, reliés à un IPP et non à un nom : pseudonymisés, pas anonymes.
- Avec LUKS, un redémarrage imprévu laisse le poste arrêté jusqu'à ce que quelqu'un tape le mot de passe.
- Un hébergeur certifié HDS avec un coffre de clés (KMS, HSM) séparerait la clé de la machine : hors de portée ici.

## Mesures
`ContratChiffrement` lit la table comme un voleur (SQLite et PostgreSQL) : aucune identité lisible.
`scripts/essai-exploitation.sh` : migration vers le disque chiffré, fermeture, mauvais mot de passe, réouverture.
