---
name: run-medical-monitoring
description: Lancer, piloter, tester et faire des captures d'écran du poste de surveillance medical-monitoring (serveur Java TLS + tableau de bord HTTPS/SSE + simulateur d'appareils + PostgreSQL). À utiliser pour « lancer l'appli », « démarrer le serveur », « provoquer une alerte », « screenshot du tableau de bord », « vérifier qu'un changement marche », « lancer les tests / le parcours e2e ».
---

# Lancer et piloter medical-monitoring

Un seul programme Java (`com.medmon.app.Application`) reçoit les mesures des appareils en TLS
(port 9443), lève les alertes, écrit en PostgreSQL et sert le tableau de bord sur https://localhost:8443/.
Un agent le pilote avec **`driver.mjs`** : lancement en arrière-plan, appareil de test TLS
pour provoquer des alertes, captures Playwright, requêtes SQL.

Tous les chemins sont relatifs à la racine du dépôt.

## Prérequis (déjà présents dans le conteneur cloud)

Java 21, Maven, Node 22 avec Playwright global (`require('playwright')` marche sans `npm install`),
PostgreSQL 16 local. **Docker ne tourne pas** dans le conteneur : `docker compose -f docker-compose.dev.yml up -d`
du README échoue, on utilise le PostgreSQL du système.

```bash
service postgresql start
su postgres -c "psql -c \"CREATE USER medmon PASSWORD 'medmon';\" -c 'CREATE DATABASE medmon OWNER medmon;'"   # une fois
```

## Piloter l'application (chemin agent)

```bash
D=.claude/skills/run-medical-monitoring/driver.mjs
node $D up                      # certificat + mvn package si absents, app + 6 appareils simulés en arrière-plan
node $D inject 199 160 6        # appareil de test APP-199 (certificat créé au besoin) : 160 bpm → alerte HAUTE critique après 3 s
node $D inject 198 86 8 SATURATION_OXYGENE   # autre paramètre : SATURATION_OXYGENE, PRESSION_SYSTOLIQUE, TEMPERATURE...
node $D ack 199                 # acquitte les alertes de la chambre (enregistré, audité, diffusé)
node $D audit                   # journal d'audit
node $D alerts                  # GET /api/alertes/actives
node $D raw "MESURE|v1|cassé"   # ligne invalide : doit être rejetée sans couper le serveur
node $D ss target/run/ensemble.png              # vue d'ensemble
node $D ss target/run/detail.png detail:199     # tiroir détail d'une chambre
node $D ss target/run/journal.png journal       # journal des alertes
node $D ss target/run/mobile.png mobile         # 390 × 844
node $D sql "select niveau, valeur_declenchement, fin from alerte where chambre='199'"
node $D status                  # PID + /api/sante (si la branche l'a)
node $D reset                   # TRUNCATE mesure, alerte
node $D down
```

`node $D` sans argument affiche l'aide. Journaux : `target/run/app.log` et `target/run/sim.log`.
Chaque `ss` imprime le nombre de cartes, l'état « Temps réel » et les erreurs JS de la page :
**ouvrir la capture avec Read** pour la regarder.

Après une modification du code Java ou du front (les fichiers web sont dans le jar) :
`node $D down && mvn -q -B package -DskipTests && node $D up`. `up` ne recompile que si le jar manque.

## Régie de la simulation (panneau admin, port 8444)

Le simulateur sert https://localhost:8444/ (mot de passe du compte `admin` affiché dans `target/run/sim.log` au premier
lancement, stocké dans `config/admins.properties`). Provoquer un cas sans navigateur :

```bash
C=$(curl -sk -c - -d 'identifiant=admin&motdepasse=<mdp>' https://localhost:8444/api/connexion | awk '/medmon_regie/{print $6"="$7}')
curl -sk -b "$C" -H 'X-Medmon-Action: 1' --data-urlencode 'script=0 FC 0 en 5s' -d cibles=PAT-003 https://localhost:8444/api/executer
curl -sk -b "$C" -H 'X-Medmon-Action: 1' -d scenario=arret-cardiaque -d cibles=PAT-001 https://localhost:8444/api/executer
```

Jouer toute la bibliothèque et comparer à l'attendu : `NODE_TLS_REJECT_UNAUTHORIZED=0 node e2e/scenarios-regie.js <mdp infirmier> <mdp admin>`
(~32 min, la dégradation lente dure 30 min ; `SCENARIOS=a,b` pour un sous-ensemble). Syntaxe : `docs/regie-simulation.md`.

## Tests

```bash
mvn -B test                              # tous les tests unitaires (PostgreSQL doit tourner, sinon les siens sont sautés)
node e2e/parcours.js target/parcours     # parcours A à Z, 23 étapes, ~4 min : rapport.md, captures, vidéo
```

Le parcours e2e lance lui-même l'app et le simulateur : faire `node $D down` avant, sinon les ports 8443/9443 sont pris.
Il crée sa propre base (`medmon_parcours`) et ses propres comptes, puis les supprime.

## Chemin humain

`java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.app.Application` puis, dans un autre
terminal, `... com.medmon.simulateur.Simulateur`, et ouvrir https://localhost:8443/ en acceptant le certificat.
Inutile sans écran : préférer le driver.

`up` crée les comptes « driver » (médecin) et « driver-admin » (administrateur, sans accès aux patients), mots de passe dans `target/run/<compte>.txt` ; `ss`, `alerts` et `ack`
se connectent avec lui, `ss` par le vrai formulaire de connexion.

## Pièges

- **Un appareil reste attaché au premier patient annoncé** (`reception.verrouillerPatient`) : réutiliser `inject 199`
  pour un autre patient est refusé. `reset` vide la base mais pas la mémoire du serveur : faire `down` puis `up`.

- **Les branches divergent.** `claude/mvp` (nouveau design, `e2e/`, `/api/seuils`) et
  `claude/project-thread-np2g43` (alertes fiables, `/api/sante`, niveau `SIGNAL_PERDU`) partent de commits différents.
  Le driver attend `/` et compte les connexions dans `sim.log` pour marcher sur les deux ; `status` dit si `/api/sante` manque.
- **Changer de branche avec la même base casse l'API.** Une alerte `SIGNAL_PERDU` écrite par une branche fait planter
  `NiveauAlerte.valueOf` sur une autre : `/api/alertes/actives` répond 500 et le serveur **ferme la connexion**
  (Node : `fetch failed … other side closed`, curl : réponse vide). Faire `node $D reset`.
- **Accents en `?` dans les journaux** : la JVM suit la locale POSIX du conteneur. Le driver passe
  `-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8`.
- Certificat auto-signé : le driver met `NODE_TLS_REJECT_UNAUTHORIZED=0` et Playwright `ignoreHTTPSErrors`.
  `curl -k` pour les appels à la main.
- Une alerte n'apparaît qu'après le délai de confirmation sur la branche « alertes fiables » (3 s en critique, 10 s sinon) :
  injecter au moins 6 s. Sur `claude/mvp` elle est immédiate.
- Une chambre injectée passe « Hors ligne / Appareil silencieux » ~5 s après la fin de `inject` : c'est attendu.
- Le simulateur produit des épisodes aléatoires (2 % par mesure) : d'autres alertes que la vôtre peuvent apparaître.

## Dépannage

| Symptôme | Cause / correction |
| --- | --- |
| `délai dépassé : tableau de bord sur :8443` | L'app s'est arrêtée : lire `target/run/app.log` (souvent PostgreSQL arrêté → `service postgresql start`). |
| `connect ECONNREFUSED 127.0.0.1:9443` sur `inject` | App non lancée : `node $D up`. |
| `fetch failed … other side closed` sur `alerts` | Erreur 500 côté serveur, voir `app.log` ; après un changement de branche : `node $D reset`. |
| `docker compose up` : `failed to connect to the docker API` | Pas de démon Docker ici, utiliser `service postgresql start`. |
