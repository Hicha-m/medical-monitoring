# 0015. Régie de la simulation servie par le simulateur, avec un langage de scénario

- Statut : acceptée
- Date : 2026-12-18
- Exigences : F10 (appareils simulés), tests des fausses alertes, démonstration

## Contexte
Pour tester et montrer le poste de surveillance, il faut provoquer à la demande **tous les cas** : un patient qui
meurt, une urgence qui se dégrade lentement, une fausse alerte (capteur déplacé, électrode décollée), une panne
(capteur débranché, réseau coupé, appareil figé, horloge déréglée) et une attaque (trame corrompue, usurpation,
inondation). Le simulateur ne produisait que des épisodes aléatoires, et l'appareil de test du skill une valeur fixe.

## Options
| Option | Pour | Contre |
| --- | --- | --- |
| A. Panneau dans le poste de surveillance (port 8443), rôle admin | une seule URL | le programme de l'hôpital contiendrait un moyen d'**inventer des constantes** : une porte dérobée en production, et les mesures ne passeraient plus par le réseau, le TLS et les contrôles qu'on veut tester |
| **B. Panneau dans le simulateur (port 8444), comptes admin séparés** | ne pilote que les appareils simulés ; chaque mesure suit le vrai chemin (socket TLS mutuel → contrôles → alertes) ; rien à désactiver en production | deux URL pendant les essais |
| C. Fichiers de scénarios rejoués en ligne de commande | simple, reproductible | pas de contrôle en direct pendant une démonstration |

## Décision
Option B, avec ce que C apporte :
- `com.medmon.simulateur.regie.ServeurRegie` : HTTPS (`HttpsServer` du JDK), **comptes administrateurs distincts des
  soignants** (`config/admins.properties`, même mécanisme PBKDF2 et anti force brute), cookie de nom différent
  (`__Host-medmon_regie`), écoute sur 127.0.0.1 par défaut, commandes en POST avec contrôle d'`Origin` et en-tête
  `X-Medmon-Action` (CSRF), chaque commande tracée avec l'identifiant de l'administrateur.
- `GenerateurPilote` enveloppe chaque générateur : automatique, ou **consigne** atteinte par une rampe douce puis
  maintenue, et retour progressif à l'automatique. Le générateur continue d'avancer sous consigne : pas de saut au
  relâchement.
- Un **langage de scénario** d'une action par ligne (`20s FC 0 en 4s`, `SPO2 coupe`, `reseau coupe 45s`) : le même
  pour les boutons, la bibliothèque (`src/main/resources/scenarios/*.scn`, plus un dossier externe) et l'éditeur. Chaque
  scénario porte son résultat attendu (`@attendu`), qui sert de critère de test.

## Conséquences
- Une anomalie injectée par la régie traverse exactement le chemin d'une vraie mesure : ce qu'on observe sur le poste
  est ce qui se passerait avec un vrai moniteur.
- `e2e/scenarios-regie.js` joue la bibliothèque contre le poste et compare l'observé à l'attendu : résultats dans
  [regie-essais.md](../regie-essais.md).
- Le poste de surveillance n'a reçu aucune modification.
- Les scénarios enregistrés depuis le navigateur restent dans ce navigateur (localStorage) ; pour les partager, les
  exporter en `.scn` dans le dossier `scenarios/`.
