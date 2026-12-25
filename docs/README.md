# Documentation de medical-monitoring

Le fil suit la demande du professeur : **analyse, puis conception, puis choix justifiés par des mesures**.

| Document | Contenu |
| --- | --- |
| [analyse.md](analyse.md) | Consigne, acteurs, exigences numérotées, contraintes, risques |
| [architecture.md](architecture.md) | Schémas : contexte, composants, parcours d'une mesure, alertes, sécurité, threads, déploiement |
| [base-de-donnees.md](base-de-donnees.md) | Schéma de la base, index, volumétrie, ce qui a changé depuis le premier schéma |
| [seuils.md](seuils.md) | D'où vient chaque seuil d'alerte : source, adaptation ou choix à faire valider |
| [protocole.md](protocole.md) | Format des messages appareil → serveur |
| [interoperabilite.md](interoperabilite.md) | Export HL7 FHIR R4 et HL7 v2 : requêtes, codes, vérification de la conformité |
| [recette.md](recette.md) | Recette DEV-01 à DEV-10 : scénario, résultat avant et après correction, comment la rejouer |
| [jeu-de-reference.md](jeu-de-reference.md) | Rejeu du jeu de données des consignes : scénarios, vérifications, limites |
| [adr/](adr/README.md) | Décisions d'architecture (ADR) : contexte, options, choix, conséquences |
| [qualite.md](qualite.md) | Couverture des tests et failles connues des dépendances : mesures, comment les relancer |
| [decisions.md](decisions.md) | Tableau de décision chiffré (bancs de performance), référencé par les ADR |
| [securite-menaces.md](securite-menaces.md) | Fiche des menaces (STRIDE) : chaque attaque, sa parade, le test qui la prouve, ce qui reste ouvert |
| [deploiement.md](deploiement.md) | Mise en ligne sur un VPS avec Docker : installation, HTTPS public, comptes, sauvegardes, exploitation |
| [supervision.md](supervision.md) | Que veut dire l'état du poste, qui le vérifie de l'extérieur, que faire à chaque problème |
| [performances.md](performances.md) | Ce qui ralentit l'affichage des patients : chaque élément mesuré, corrigé ou non, et les outils (JUnit, Chromium, JFR, VPS) |
| [bancs/campagnes.md](bancs/campagnes.md) | Campagnes MET-01 à MET-12 : charge, alarmes simultanées, pannes et reprise, limites |
| [bancs/longue-duree.md](bancs/longue-duree.md) | 24 h à 1 000 patients, avec accès interdits pendant la charge (MET-05, MET-12) |
| [bancs/](bancs/) | Protocole et résultats de chaque test de performance, itération par itération |

Les schémas sont écrits en [Mermaid](https://mermaid.js.org/) : GitHub les affiche directement.
