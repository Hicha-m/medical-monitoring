# 0029. Deux réseaux Docker, images à version fixe

- Statut : acceptée (à relire par l'équipe avec la PR)
- Date : 2026-12-23
- Exigences : N3, N9 ; consignes Docker, étapes 7 à 10

## Contexte
Tous les conteneurs partageaient un seul réseau. La base n'était publiée sur aucun port, mais le simulateur et Caddy, qui n'en
ont pas besoin, pouvaient s'y connecter, et la base pouvait sortir vers Internet. Les images suivaient des étiquettes
mobiles (`postgres:16`, `cloudflared:latest`) : deux déploiements pouvaient différer sans que le dépôt change.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Un seul réseau, base protégée par son mot de passe | rien à changer | une seule barrière ; matrice des consignes non respectée |
| **Réseau `donnees` (interne) pour la base, réseau `interne` pour le reste** | accès impossible sans route, même avec le mot de passe | le poste est dans les deux |
| Un réseau par paire de services | plus fin | plus de configuration, sans accès en trop supprimé |

## Décision
- `donnees` (`internal: true`) : base, poste, sauvegarde. Aucune sortie vers Internet.
- `interne` : poste, simulateur, Caddy. Adresses inchangées (Caddy 172.28.0.10, passerelle 172.28.0.1).
- Images à version précise. L'image est à relever à la main pour recevoir les correctifs de sécurité.
- `scripts/verifier-reseau.sh` remplit la matrice depuis chaque conteneur ; `scripts/essai-exploitation.sh` l'exécute.

## Conséquences
- Au prochain déploiement, `docker compose up -d` recrée les conteneurs une fois ; les volumes ne changent pas.
- Le poste reste le seul point de passage vers la base : s'il est compromis, elle l'est aussi.

## Mesures
Avant : 3 écarts sur 10 (simulateur vers base, Caddy vers base, base vers Internet). Après : 10 conformes. Passage de l'ancienne
à la nouvelle composition essayé avec données en place. D-40.
