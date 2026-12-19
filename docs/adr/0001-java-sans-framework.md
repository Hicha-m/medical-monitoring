# 0001. Java 21 sans framework

- Statut : acceptée (imposée par le professeur)
- Date : 2026-12-13
- Exigences : contrainte « Java from scratch »

## Contexte
Le professeur demande du Java « from scratch » : Spring Boot est « la grosse artillerie » pour un projet de cette taille.
Il faut quand même un serveur HTTPS, l'accès à la base et des sockets TLS.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Spring Boot | tout prêt | interdit, cache le fonctionnement réseau qu'on veut montrer |
| Micro-framework (Javalin, Helidon SE) | léger | reste un framework, hors consigne |
| JDK seul : `HttpsServer`, `SSLServerSocket`, JDBC | aucune dépendance sauf le pilote JDBC, tout est visible et expliquable | plus de code (pool, JSON, routes) |

## Décision
JDK 21 seul. Seules dépendances : le pilote JDBC de chaque base, JUnit pour les tests. Build Maven.

## Conséquences
- On écrit nous-mêmes un petit pool de connexions, la sérialisation JSON et le routage HTTP : c'est du code à tester,
  mais chaque mécanisme peut être expliqué en soutenance.
- Java 21 apporte les threads virtuels ([ADR 0009](0009-concurrence.md)) et les records.

## Mesures
Voir le [tableau de décision](../decisions.md), D-13 : démarrage 0,64 s, 105 Mo de RAM au repos, 1,5 Mo de dépendances.
