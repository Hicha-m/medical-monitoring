# Rejouer le jeu de données de référence

Les consignes fournissent un jeu de données fixe (`reference-v1/`, copié à l'identique). `RejeuReference` l'envoie à un vrai poste comme
le feraient de vrais moniteurs : une connexion TLS mutuelle chacun, plus celle du SIH pour les admissions et les transferts.
Les valeurs, leur ordre et leurs écarts viennent des fichiers ; seule la date de départ change.

| Scénario | Ce qui est rejoué | Ce qui est vérifié en base |
| --- | --- | --- |
| REF-REA-6 | 6 moniteurs, 5 paramètres, 60 s | les 1 800 mesures : valeur, ordre, heure à 0,1 s près, bon patient, bon lit ; aucune alerte |
| LOAD-16 | 16 flux virtuels, en même temps que REF-REA-6 | les 4 800 mesures ; aucune ligne refusée |
| TECH-01 | REF-REA-6, moniteur 3 coupé de 10 à 20 s, lien avec la centrale coupé de 25 à 35 s | 1 450 mesures reçues, les 350 des coupures absentes ; « signal perdu » pour chaque coupure, refermée au retour |
| MAP-01 | parcours MIMIC : urgences, réanimation, médecine, sortie | trois places dans l'ordre, séjour clos, aucun lit à la sortie, numéro de séjour source gardé |

## Lancer
```bash
mvn test -Dtest=RejeuReferenceTest           # vérification automatique, à la vitesse 4, environ 80 s
scripts/rejouer-reference.sh                 # devant l'écran, en temps réel : https://localhost:8443
scripts/rejouer-reference.sh 4 TECH-01       # un seul scénario, quatre fois plus vite
```
La vitesse est limitée à 4 : au-delà, un moniteur dépasserait les 20 mesures par seconde que le poste accepte.

## Choix et limites
- MAP-01 dure 68 heures dans MIMIC ; il est ramené à une minute, proportions gardées. Il n'a ni moniteur ni mesure, comme dans la source.
- Pendant une coupure, le moniteur rejoué ne garde rien : les mesures sont perdues, pas renvoyées.
- Ces valeurs sont inventées pour tester le transport. Elles ne justifient **aucun seuil**.
- L'enregistrement Barcelona SICU n'est pas rejoué : le jeu n'en contient que la référence.
- Deux défauts du jeu d'origine sont contournés : `device_events.csv` écrit `SYN-REA-MON-03` pour `SYN-REA-MON-003`, et la ligne de sortie
  de `map01_movements.csv` a une colonne de moins que l'en-tête.
