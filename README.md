# medical-monitoring

Surveillance de patients en temps réel. Des appareils (simulés) envoient les paramètres vitaux
par sockets TLS à un programme Java unique, installé sur le poste de surveillance du service.
Ce programme lève les alertes, enregistre l'historique en base et sert le tableau de bord
(HTML + CSS + JS vanilla, mis à jour en temps réel par SSE).

Java 21, Maven, sans framework. Seule dépendance d'exécution : le pilote JDBC PostgreSQL.

## Démonstration en une commande

```bash
docker compose -f docker-compose.dev.yml up -d   # base PostgreSQL
./scripts/demo.sh                                # poste + simulateur, 12 lits ; Ctrl+C arrête tout
```

Réglages dans `deploiement/demo.properties` : alertes spontanées 25 fois plus rares et escalade raccourcie ; les
réglages par défaut ne changent pas.

## Lancer séparément

```bash
./scripts/generer-certificat.sh          # autorité, certificat du serveur et des 6 appareils (certs/)
docker compose -f docker-compose.dev.yml up -d   # base PostgreSQL (medmon / medmon)
mvn package                              # compile et lance les tests

# 1) le programme du poste de surveillance
java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.app.Application

# 2) dans un autre terminal, les appareils simulés
java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.simulateur.Simulateur
```

Ouvrir https://localhost:8443/ (le navigateur ne connaît pas l'autorité de développement : accepter
l'avertissement, ou importer `certs/autorite.crt`). Au premier lancement, le compte `infirmier` est créé
et son mot de passe affiché dans la console. Autres comptes :
`java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.securite.OutilCompte <identifiant>`.

Sécurité : TLS 1.3/1.2 seulement, TLS mutuel entre appareils et serveur (chaque appareil a son certificat,
dont le nom doit correspondre à l'identifiant des mesures), connexion des soignants (mots de passe PBKDF2,
session de 12 h, blocage après 5 échecs). `securite.mode=production` refuse de démarrer avec les mots de
passe par défaut.

Pour voir le tableau de bord seul, sans base ni simulateur :
`java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.web.DemoWeb`

Chaque commande accepte en argument un fichier `.properties` qui surcharge
`src/main/resources/config.properties` (ports, seuils, nombre d'appareils, probabilité d'anomalie...).
Les variables d'environnement `MEDMON_<CLE>` surchargent aussi la configuration (ex. `MEDMON_DB_URL`).

## Régie de la simulation (panneau admin)

Le simulateur sert aussi https://localhost:8444/ : contrôle complet des patients simulés (consignes, décès, urgences,
fausses alertes, pannes de capteur et de réseau, attaques), bibliothèque de 29 scénarios avec leur résultat attendu
et éditeur de scénarios. Comptes administrateurs séparés des soignants (`config/admins.properties`, le mot de passe
du compte `admin` s'affiche au premier lancement). Mode d'emploi : [docs/regie-simulation.md](docs/regie-simulation.md).

## Déployer (VPS, Docker)

```bash
cp deploiement/env.exemple .env && nano .env          # mots de passe, nom public, premier compte
docker compose up -d --build                          # poste (mode production) + PostgreSQL
docker compose --profile simulateur up -d             # + appareils simulés
docker compose --profile domaine up -d                # + HTTPS public Let's Encrypt (Caddy)
```

Guide complet (pare-feu, certificats, comptes, sauvegardes) : [docs/deploiement.md](docs/deploiement.md).
Le détail des mesures est gardé pendant le séjour et 48 h après, dans un budget de place, puis résumé (ADR 0016 et 0018).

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

- **Vue d'ensemble** : indicateurs du service, bandeau des alertes en cours (les 8 plus urgentes), une carte par chambre
  (courbe de la dernière minute, valeur en grand, plage normale), filtres « En alerte » et « Silencieuses ».
- **Détail patient** (clic sur une carte, une alerte ou une ligne du journal) : tendance sur 10 min à 7 jours
  avec plage normale et périodes en alerte, statistiques, alertes des 24 h, bouton « Acquitter ».
- **Journal des alertes** : toutes les alertes des dernières 24 h.

- **Alarme sonore et escalade** : une alerte non acquittée sonne, est rappelée, puis appelle le médecin
  ([ADR 0023](docs/adr/0023-alarme-sonore-escalade.md)). L'acquittement est enregistré en base et partagé par tous les écrans.
- **Exports** (médecin) : HL7 FHIR R4 et HL7 v2 ([docs/interoperabilite.md](docs/interoperabilite.md)).

## Architecture

| Package | Rôle |
| --- | --- |
| `modele` | Mesure, Alerte, Seuil, TypeParametre |
| `protocole` | Format des messages appareil → serveur ([docs/protocole.md](docs/protocole.md)) |
| `simulateur` | Appareils simulés : fréquence cardiaque réaliste avec épisodes de tachycardie et bradycardie |
| `reception` | Serveur `SSLServerSocket`, un thread virtuel par appareil |
| `traitement` | Moteur d'alertes générique par paramètre, pipeline : diffusion d'abord, puis alertes, puis historique |
| `persistance` | Interfaces des repositories + implémentation PostgreSQL en JDBC pur (changement de SGBD par `db.type`) |
| `interop` | Export en lecture HL7 FHIR R4 et HL7 v2 |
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
