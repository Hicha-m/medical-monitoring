# medical-monitoring

Surveillance de patients en temps réel. Des appareils (simulés) envoient les paramètres vitaux
par sockets TLS à un programme Java unique, installé sur le poste de surveillance du service.
Ce programme lève les alertes, enregistre l'historique en base et sert le tableau de bord
(HTML + CSS + JS vanilla, mis à jour en temps réel par SSE).

Java 21, Maven, sans framework. Seules dépendances d'exécution : les pilotes JDBC PostgreSQL et SQLite.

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
l'avertissement, ou importer `certs/autorite.crt`). Au premier lancement, les comptes `infirmier`, `medecin`
et `admin` sont créés et leurs mots de passe affichés dans la console. L'administrateur arrive sur sa propre page
(https://localhost:8443/admin.html) : comptes, appareils à révoquer, journal d'audit, état du poste. Il ne voit aucun patient.

Sécurité : TLS 1.3/1.2 seulement, TLS mutuel entre appareils et serveur (chaque appareil a son certificat,
dont le nom doit correspondre à l'identifiant des mesures), connexion des soignants (mots de passe PBKDF2,
session de 12 h, après quoi l'écran affiche et sonne sans pouvoir agir, blocage après 5 échecs), trois rôles, identités des patients chiffrées en base
(clé dans `config/cle-donnees.key` : la perdre rend les identités illisibles). `securite.mode=production` refuse de démarrer avec les mots de
passe par défaut. Détail : [fiche des menaces](docs/securite-menaces.md).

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
Avec Docker, il est en plus limité à 24 h, et le résumé par minute à 30 jours (`MEDMON_CONSERVATION_*`, 0 = sans limite d'âge).

## Parcours de test de A à Z

`e2e/parcours.js` joue la démonstration de la soutenance et la vérifie en 25 étapes, à l'écran **et** en base :
connexion et TLS mutuel, seuils adaptés à la pathologie, fausse alerte ignorée, urgence, alarme sonore, escalade
jusqu'au médecin, acquittement partagé, export FHIR, arrêt cardiaque, usurpation, coupure réseau, administration,
panne et redémarrage du poste. Tout est déclenché depuis la régie. Il crée sa propre base (`medmon_parcours`) et ses
propres comptes, puis les supprime. Avec ffmpeg, il monte aussi une vidéo légendée : la vidéo de secours de la démo.

```bash
mvn package                        # PostgreSQL doit tourner ; ports 8443, 8444 et 9443 libres
npm install --no-save playwright   # une fois
node e2e/parcours.js target/parcours   # rapport.md, captures et parcours.mp4 ; environ 4 min
```

## Interface

- **Patients** : l'alerte la plus urgente en barre avec « Acquitter », les autres en dessous, les indicateurs du service, une
  carte par chambre (courbe de la dernière minute, valeur en grand, seuils), filtres « En alerte » et « Sans signal ».
  Deux services, réanimation et USC : le choix en haut filtre les patients, jamais les alertes en cours ([ADR 0037](docs/adr/0037-deux-services.md)).
  Couleur du cadre = gravité : rouge critique, jaune avertissement, bleu signal perdu ([ADR 0026](docs/adr/0026-interface-lisible.md)).
- **Détail patient** (clic sur une carte, une alerte ou une ligne du journal) : tendance sur 10 min à 7 jours
  avec plage normale et périodes en alerte, statistiques, alertes des 24 h, bouton « Acquitter ».
- **Seuils d'alerte** (dans le détail) : visibles par tous, réglables par le médecin pour ce patient, avec retour aux seuils
  de la pathologie ([ADR 0025](docs/adr/0025-seuils-reglables.md)).
- **Seuils** (menu) : seuils de tout le service, réglables par le médecin. L'écran dit combien de patients changent avant
  d'enregistrer ; les seuils d'une maladie ou d'un patient restent prioritaires ([ADR 0027](docs/adr/0027-seuils-du-service.md)).
- **Alertes** : toutes les alertes des dernières 24 h, filtres « En cours » et « Critiques », « Revoir ».
- **Sortis** : patients sortis et bilan de leur séjour, avec recherche.
- **Alarme sonore et escalade** : une alerte non acquittée sonne, est rappelée, puis appelle le médecin
  ([ADR 0023](docs/adr/0023-alarme-sonore-escalade.md)). L'acquittement est enregistré en base et partagé par tous les écrans.
- **Courbes ECG et pouls** (dans le détail) : en direct, simulées, jamais enregistrées ([ADR 0035](docs/adr/0035-courbes-en-direct.md)).
- **Bilan en PDF** (médecin) : séjour en cours ou terminé ([ADR 0036](docs/adr/0036-bilan-pdf.md)).
- **Exports** (médecin) : HL7 FHIR R4 et HL7 v2 ([docs/interoperabilite.md](docs/interoperabilite.md)).
- **Administration** (compte `admin`) : comptes et rôles, révocation d'un appareil sans redémarrage, journal d'audit.

## Architecture

| Package | Rôle |
| --- | --- |
| `modele` | Mesure, Alerte, Seuil, TypeParametre |
| `patients`, `admissions` | Patients, séjours et pathologies ; registre des séjours en cours et seuils de chaque patient |
| `protocole` | Format des messages appareil → serveur ([docs/protocole.md](docs/protocole.md)) |
| `simulateur` | Programme séparé : moniteurs simulés (6 paramètres, 22 pathologies, 2 services), SIH et régie |
| `reception` | Serveur `SSLServerSocket`, un thread virtuel par appareil |
| `traitement` | Moteur d'alertes générique par paramètre, pipeline : diffusion d'abord, puis alertes, puis historique |
| `persistance` | Interfaces des repositories, PostgreSQL et SQLite en JDBC pur (choix par `db.type`), conservation, écriture par lots |
| `securite` | Comptes, rôles et droits, mots de passe, chiffrement des identités |
| `interop` | Export en lecture HL7 FHIR R4 et HL7 v2 |
| `export` | Bilan du séjour en PDF |
| `web` | `HttpsServer` du JDK, flux SSE `/events`, API JSON, page du tableau de bord |
| `app` | `Application` : assemble le tout |

## Choix techniques et mesures

Chaque choix est justifié par une mesure dans le [tableau de décision](docs/decisions.md) :
5000 appareils tenus à 1 mesure/s (latence p99 appareil → écran de 7 ms, 9 % du CPU).
Bancs d'essai : paquet `com.medmon.banc`, scripts `scripts/banc-charge.sh` et `scripts/campagne-charge.sh`,
résultats bruts dans `docs/bancs/`. État du programme en marche : `https://localhost:8443/api/sante`.

## Limites actuelles

- **Un seul poste** : s'il tombe, la surveillance s'arrête. Il se restaure en quelques minutes depuis la sauvegarde du
  jour (24 h de données perdues au pire), mais il n'y a pas de poste de secours ([ADR 0022](docs/adr/0022-sauvegardes-supervision.md)).
- Les sauvegardes sont chiffrées et vérifiées, mais restent sur le serveur tant qu'on ne les copie pas ailleurs.
- La clé des identités est sur la même machine que la base ; un vrai service la mettrait dans un coffre de clés, chez un
  hébergeur certifié HDS ([déploiement, section 11](docs/deploiement.md)).
- Pas de double authentification, ni de traçage des consultations de dossiers.
- L'escalade n'appelle que les écrans ouverts : ni téléphone, ni bip hors du poste ([ADR 0023](docs/adr/0023-alarme-sonore-escalade.md)).
- Courbes ECG et pouls simulées, sans valeur diagnostique : les alertes viennent des mesures, et la fibrillation ventriculaire n'est pas
  dessinée ([ADR 0035](docs/adr/0035-courbes-en-direct.md)).
- Exports FHIR et HL7 en lecture seule, sans OAuth2 ni envoi automatique ([ADR 0024](docs/adr/0024-interoperabilite-fhir-hl7.md)).
