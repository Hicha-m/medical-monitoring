# 0002. Un seul programme sur le poste de surveillance

- Statut : acceptée (piste du mail du professeur)
- Date : 2026-12-13
- Exigences : N1 (affichage le plus rapide possible), N7

## Contexte
Il faut recevoir les mesures, les traiter, les stocker et les afficher. Le professeur propose de réunir serveur et
tableau de bord dans un même programme, sur le poste de surveillance du service.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Serveur central + application de tableau de bord séparée | découplage, plusieurs postes | un saut réseau et un protocole de plus entre réception et écran |
| Un seul programme qui sert aussi la page web | chemin le plus court réception → écran, un seul déploiement | le poste de surveillance doit tenir la charge |

## Décision
Un seul processus Java : réception TLS, moteur d'alertes, écriture en base et serveur HTTPS du tableau de bord.
Le navigateur du poste ouvre `https://localhost:8443/`.

## Conséquences
- La mesure va de la socket de l'appareil à la file SSE du navigateur dans le même processus, sans base ni réseau
  intermédiaire.
- D'autres écrans peuvent ouvrir le tableau de bord à distance, d'où la connexion obligatoire ([ADR 0007](0007-securite.md)).
- La charge de 1000 patients repose sur une seule machine : c'est ce que mesurent les bancs.
