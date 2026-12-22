# 0019. Trois rôles, vérifiés par le serveur sur chaque route

- Statut : acceptée
- Date : 2026-12-22
- Exigences concernées : N5 ; menaces W1, W8, W10, W11

## Contexte
Tous les comptes avaient les mêmes droits. Un soignant pouvait lire le journal d'audit, personne ne pouvait gérer les
comptes sans la ligne de commande et un redémarrage, et rien ne distinguait qui soigne de qui administre.

## Options étudiées
| Question | Options | Choix |
| --- | --- | --- |
| Granularité | un droit par compte / **rôles fixes composés de droits** / rôles modifiables | trois rôles en `enum` : lisibles, testables, rien à mal configurer |
| L'administrateur voit-il les patients ? | oui (compte tout-puissant) / **non** | non : le RGPD demande de limiter l'accès aux personnes qui en ont besoin, et un compte admin volé ne donne aucun dossier |
| Où vérifier | dans la page / **dans le serveur, à chaque requête** | cacher un bouton ne protège rien |
| Prise en compte d'un changement | à la prochaine connexion / au redémarrage / **tout de suite** | un compte supprimé perd aussi son flux temps réel déjà ouvert |

## Décision
| Rôle | Voir les patients | Acquitter | Exporter un dossier | Comptes, appareils, journal d'audit |
| --- | --- | --- | --- | --- |
| Infirmier | oui | oui | non | non |
| Médecin | oui | oui | oui | non |
| Administrateur | non | non | non | oui |

`Role` porte des `Droit` ; `ServeurWeb.protege(droit, route)` les vérifie. Un refus répond 403 et s'inscrit au journal
d'audit. Le fichier des comptes devient `identifiant=ROLE;empreinte` ; une ligne sans rôle vaut infirmier, donc un
fichier existant marche sans migration. La page `/admin.html` crée les comptes avec un mot de passe tiré par le serveur.
Le journal montré à l'administrateur est débarrassé de la pathologie et de l'issue des séjours.

## Conséquences
- S'il n'existe aucun administrateur, le poste en crée un au démarrage et affiche son mot de passe une fois dans son journal.
- On ne peut pas supprimer le dernier administrateur, ni son propre compte.
- Une personne qui soigne et administre a deux comptes.
- Pas de double authentification, ni d'annuaire (Pro Santé Connect, LDAP) : à prévoir pour un vrai hôpital.

## Mesures
`RolesTest` : chaque rôle contre chaque route, en HTTPS. `AuthentificationTest` : changements sans redémarrage.
