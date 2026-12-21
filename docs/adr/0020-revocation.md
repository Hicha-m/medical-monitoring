# 0020. Révocation des certificats sans redémarrage

- Statut : acceptée (remplace la liste de l'ADR 0012, gardée comme réglage de secours)
- Date : 2026-12-22
- Exigences concernées : N4 ; menace A3

## Contexte
Un appareil volé garde un certificat valide jusqu'à deux ans. La liste `reception.appareilsRevoques` n'était lue qu'au
démarrage : pour bloquer un appareil, il fallait couper la surveillance de tous les patients.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| CRL signée par l'autorité | standard | il faut la clé de l'autorité, volontairement absente du poste ; une connexion ouverte n'est pas coupée |
| OCSP | standard, immédiat | un service de plus à héberger, et que faire s'il ne répond pas ? |
| Certificats très courts (24 h) | rien à révoquer | un renouvellement en panne coupe tous les appareils |
| **Registre dans la base du poste** | immédiat, coupe la connexion ouverte, aucun service en plus | propre à ce poste |

Un seul serveur vérifie les certificats (ADR 0002) : les standards, faits pour prévenir des tiers, n'apportent rien ici.

## Décision
Table `revocation` (appareil, numéro de série ou `*`), copie en mémoire. L'administrateur clique « Révoquer » : le
certificat est refusé, la connexion ouverte est coupée, la révocation est enregistrée puis tracée. Dans cet ordre : si la
base est en panne, l'appareil est quand même bloqué et la page le signale. Révoquer un numéro de série laisse passer un
nouveau certificat donné au même appareil.

## Conséquences
- Le patient de l'appareil révoqué déclenche « signal perdu » : c'est voulu, il n'est plus surveillé.
- L'expiration de chaque certificat est visible dans la page ; celle du poste est signalée 30 jours avant.
- Avec plusieurs postes, il faudrait partager le registre ou passer à une CRL.

## Mesures
Appareil simulé révoqué pendant qu'il envoie : connexion coupée en 13 ms, refusé à chaque nouvel essai, les autres
appareils intacts ; rétabli, il revient en 3,5 s (son délai de reconnexion). `TlsMutuelTest`, `RolesTest`.
