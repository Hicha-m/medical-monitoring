# 0033. Une alerte s'affiche avant d'être écrite en base

- Statut : acceptée (complète l'[ADR 0012](0012-durcissement.md))
- Date : 2026-12-24
- Exigences : consigne « affichage le plus rapide possible » ; hicham : « le monitorage, c'est avant tout afficher, ce
  n'est pas écrire dans la base de données »

## Contexte
Les mesures partaient déjà vers l'écran avant la base, mais pas les alertes : le poste les insérait en base pour obtenir
leur numéro, puis les affichait. Base en bonne santé, cela coûtait peu. Base **bloquée** (verrou, disque saturé), l'alerte
attendait, et les mesures suivantes du même patient avec elle : son écran se figeait au pire moment.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Écrire puis afficher (avant) | l'alerte a tout de suite son numéro | l'écran dépend de la base |
| Afficher puis écrire, dans le même thread | simple | l'alerte est rapide, mais les mesures suivantes du patient attendent encore |
| Numéros réservés d'avance par le poste | un seul envoi à l'écran | l'acquittement doit quand même attendre la ligne en base, et la numérotation change |
| **Afficher, puis confier l'écriture à un autre thread** | la base ne retarde plus rien | l'alerte est envoyée deux fois : sans numéro, puis avec |

## Décision
1. `PipelineTraitement` diffuse l'alerte, sans numéro, et la dépose dans une file en mémoire.
2. Le thread `ecrivain-alertes` l'enregistre, dans l'ordre des événements, puis la diffuse de nouveau avec son numéro.
3. Base en panne : l'écriture reste dans la file et est réessayée chaque seconde. Une ligne refusée 10 fois passe
   derrière les autres, pour ne pas bloquer la file. À l'arrêt du poste, la file est vidée avant de fermer la base.

**L'instant sans numéro.** L'acquittement s'enregistre sur la ligne de l'alerte, il lui faut donc son numéro. Un appui
sur « Acquitter » pendant cet instant n'est pas perdu : le bouton affiche « Envoi… » et la page envoie l'acquittement
dès que le numéro arrive. Jusque-là l'alarme continue, car les autres écrans ignorent encore que quelqu'un s'en occupe.
La page reconnaît les deux envois (patient, paramètre, sens, gravité, début) : l'alerte n'est ni doublée, ni sonnée deux
fois. Un écran ouvert à cet instant la voit aussi : `/api/alertes/*` ajoute les alertes en mémoire à celles de la base.

## Conséquences
- Si le programme est tué net entre l'affichage et l'écriture (quelques millisecondes, ou toute la durée d'une panne de
  base), l'alerte n'est pas dans l'historique. Au redémarrage, elle est levée de nouveau si le patient est encore hors plage.
- Fermer la page pendant « Envoi… » annule l'acquittement : l'alerte continue de sonner, ce qui est le bon sens d'erreur.
- `/api/sante` signale `ALERTES_NON_ENREGISTREES` quand une alerte attend la base depuis plus de 2 s.

## Mesures
`scripts/banc-alertes.sh`, vrai poste et PostgreSQL, de l'envoi par le moniteur à la réception sur le flux de l'écran.
Deux passages par version, pire valeur des deux ([`bancs/alertes.csv`](../bancs/alertes.csv)) :

| Situation | Avant : médiane / max | Après : médiane / max |
| --- | --- | --- |
| Une alerte à la fois (200) | 2,3 / 14 ms | 1,0 / 4 ms |
| 500 patients au même instant | 40 / 96 ms | 17 / 23 ms |
| Table des alertes bloquée 3 s (20) | **3 009 / 3 009 ms** | **2,0 / 6,2 ms** |
| Mesure suivante du même patient, table bloquée | max 2 809 ms | max 2,7 ms |

Le délai de confirmation (3 s ou 10 s, [ADR 0006](0006-fausses-alertes.md)) n'est pas compris : c'est un choix clinique.
Tests : `AlerteAvantBaseTest`, `PipelineTraitementTest`. D-44.
