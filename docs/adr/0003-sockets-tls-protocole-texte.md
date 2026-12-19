# 0003. Sockets TLS et protocole texte d'une ligne par mesure

- Statut : acceptée
- Date : 2026-12-18
- Exigences : F1, N3, séance 15:19 (« définir le format des messages »)

## Contexte
Les appareils envoient une mesure par seconde, en continu. Le professeur impose des sockets protégées par SSL/TLS et
demande de comparer avec HTTP.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Une requête HTTPS par mesure | standard | négociation et en-têtes à chaque mesure, beaucoup plus lourd à 1000 mesures/s |
| Socket TLS persistante + JSON | lisible, extensible | parseur à écrire, messages 2 à 3 fois plus longs |
| Socket TLS persistante + ligne texte `MESURE|v1|...` | lu avec un `BufferedReader`, compact, version dans chaque ligne | format maison à documenter |

## Décision
Une connexion TLS persistante par appareil, une ligne UTF-8 par mesure, champs séparés par `|`, version `v1` en
deuxième champ. Détail : [protocole.md](../protocole.md).

## Conséquences
- La négociation TLS n'a lieu qu'à la connexion.
- Une ligne invalide ou trop longue est rejetée et comptée, sans fermer la connexion.
- Le serveur ne répond pas : une mesure perdue pendant une reconnexion est invisible. Un numéro de séquence
  (protocole v2) est envisagé.

## Mesures
Voir le [tableau de décision](../decisions.md) :
- D-11 : une connexion TLS par mesure coûte environ 600 fois plus de CPU qu'une connexion persistante.
- D-12 : un message groupé par patient économise des messages, mais le gain en CPU est négligeable. On garde donc une ligne par mesure, qui suit naturellement la fréquence propre à chaque paramètre.
- D-09 : limites de la réception (connexions, longueur de ligne).
