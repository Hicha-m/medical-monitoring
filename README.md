# medical-monitoring

Surveillance de patients en temps réel. Des appareils (simulés) envoient les paramètres vitaux
par sockets TLS à un programme Java unique, installé sur le poste de surveillance du service.
Ce programme lève les alertes, enregistre l'historique en base et sert le tableau de bord
(HTML + CSS + JS vanilla, mis à jour en temps réel par SSE).

Java 21, Maven, sans framework. Seule dépendance d'exécution : le pilote JDBC PostgreSQL.

## Lancer le MVP

```bash
./scripts/generer-certificat.sh          # certificat TLS de développement (certs/serveur.p12)
docker compose up -d postgres            # base PostgreSQL (medmon / medmon)
mvn package                              # compile et lance les tests

# 1) le programme du poste de surveillance
java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.app.Application

# 2) dans un autre terminal, les appareils simulés
java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.simulateur.Simulateur
```

Ouvrir https://localhost:8443/ (accepter le certificat auto-signé).

Pour voir le tableau de bord seul, sans base ni simulateur :
`java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.web.DemoWeb`

Chaque commande accepte en argument un fichier `.properties` qui surcharge
`src/main/resources/config.properties` (ports, seuils, nombre d'appareils, probabilité d'anomalie...).
Les variables d'environnement `MEDMON_<CLE>` surchargent aussi la configuration (ex. `MEDMON_DB_URL`).

## Parcours de test de A à Z

`e2e/parcours.js` lance l'application et le simulateur, pilote un vrai navigateur (Playwright)
et vérifie en 19 étapes l'interface **et** la base : connexion des appareils, ligne invalide rejetée,
alerte haute puis basse provoquées par un appareil de test, vue détail, acquittement, journal,
rechargement de la page, appareil muet, arrêt du simulateur, panne et redémarrage du serveur, affichage mobile.

```bash
mvn package && ./scripts/generer-certificat.sh   # PostgreSQL doit tourner
npm install --no-save playwright                 # une fois
node e2e/parcours.js target/parcours             # rapport.md, captures et vidéo dans target/parcours
```

## Interface

- **Vue d'ensemble** : indicateurs du service, bandeau des alertes en cours, une carte par chambre
  (courbe de la dernière minute, valeur en grand, plage normale), filtres « En alerte » et « Silencieuses ».
- **Détail patient** (clic sur une carte, une alerte ou une ligne du journal) : tendance sur 10 min à 6 h
  avec plage normale et périodes en alerte, statistiques, alertes des 24 h, bouton « Acquitter ».
- **Journal des alertes** : toutes les alertes des dernières 24 h.

L'acquittement est pour l'instant conservé dans le navigateur (localStorage), pas sur le serveur.

## Architecture

| Package | Rôle |
| --- | --- |
| `modele` | Mesure, Alerte, Seuil, TypeParametre |
| `protocole` | Format des messages appareil → serveur ([docs/protocole.md](docs/protocole.md)) |
| `simulateur` | Appareils simulés : fréquence cardiaque réaliste avec épisodes de tachycardie et bradycardie |
| `reception` | Serveur `SSLServerSocket`, un thread virtuel par appareil |
| `traitement` | Moteur d'alertes générique par paramètre, pipeline : diffusion d'abord, puis alertes, puis historique |
| `persistance` | Interfaces des repositories + implémentation PostgreSQL en JDBC pur (changement de SGBD par `db.type`) |
| `web` | `HttpsServer` du JDK, flux SSE `/events`, API JSON, page du tableau de bord |
| `app` | `Application` : assemble le tout |

## Choix techniques et mesures

Chaque choix est justifié par une mesure dans le [tableau de décision](docs/decisions.md) :
5000 appareils tenus à 1 mesure/s (latence p99 appareil → écran de 7 ms, 9 % du CPU).
Bancs d'essai : paquet `com.medmon.banc`, scripts `scripts/banc-charge.sh` et `scripts/campagne-charge.sh`,
résultats bruts dans `docs/bancs/`. État du programme en marche : `https://localhost:8443/api/sante`.

## Limites actuelles

- Un seul paramètre vital : la fréquence cardiaque.
- Seuils dans le fichier de configuration, pas encore modifiables depuis l'interface.
- Une alerte ouverte pendant une panne de base est affichée mais pas enregistrée.
