# 0039. À la fin de la session, l'écran de surveillance continue sans pouvoir agir

- Statut : acceptée (correction demandée par hicham, 2026-12-26)
- Date : 2026-12-26
- Exigences concernées : F1, F4, N3 (voir ../analyse.md)

## Contexte
L'[essai de 24 h](../bancs/longue-duree.md) l'a montré : au bout de 12 h, la session du soignant se terminait, le poste coupait le flux et la page
revenait à la connexion. Un écran laissé seul n'affichait plus rien et ne sonnait plus. Pour la sécurité d'un patient, c'est
pire que de laisser l'écran allumé.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Session plus longue ou sans fin | une ligne | n'importe qui pourrait acquitter ou régler un seuil au nom d'un soignant parti |
| Prolonger la session à chaque action | connu | un écran que personne ne touche s'éteint quand même |
| Compte « écran de service », en lecture seule, sans fin | rôle clair | un compte partagé de plus, et l'écran s'éteint encore si un soignant l'a ouvert avec le sien |
| **Garder l'affichage et l'alarme, retirer le droit d'agir** | l'écran ne s'éteint jamais seul ; chaque action reste signée par un soignant présent | un écran allumé reste lisible par qui passe devant |

## Décision
- Après `web.sessionHeures` (12 h), une session dont le flux temps réel est ouvert ne garde que le droit `CONSULTER`. Acquitter, régler un
  seuil, libérer un lit ou exporter est refusé par le serveur (401, `ecranSeul`).
- La page affiche « Session terminée », continue d'afficher et de sonner, et demande le mot de passe **sur place**. Quitter la page
  couperait l'alarme. Après la reconnexion, l'ancienne session est fermée.
- Si le flux se coupe, l'écran a 30 minutes pour revenir. Ensuite, la session est fermée pour de bon.
- Une session sans écran ouvert (administrateur, page fermée) se termine à 12 h, comme avant.
- Le cookie n'a plus de durée : le serveur décide seul de la fin. Fermer le navigateur oblige donc à se reconnecter.

## Conséquences
- Un cookie volé permet de lire les patients tant que le voleur garde un flux ouvert, même après 12 h (menace W5). Se déconnecter, changer le
  mot de passe ou supprimer le compte coupe cet accès tout de suite.
- Les sessions restent en mémoire : si le poste redémarre, chaque écran doit se reconnecter, et ne sonne pas avant.

## Vérification
`AuthentificationTest.unEcranOuvertGardeLAffichageSeul…`, `RolesTest.laFinDeSessionNEteintPasLEcranDeSurveillance`.
