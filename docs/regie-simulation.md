# Régie de la simulation (panneau admin)

Panneau web qui donne le contrôle complet des patients et des appareils simulés : faire mourir un patient,
provoquer une urgence lente ou brutale, une fausse alerte, une panne de capteur ou de réseau, une attaque.
Il est servi par le **simulateur** (port 8444), pas par le poste de surveillance : chaque anomalie part du moniteur
simulé et suit le vrai chemin (socket TLS mutuel → contrôles → moteur d'alertes → base → tableau de bord).
Choix et alternatives : [ADR 0015](adr/0015-regie-simulation.md). Résultats des essais : [regie-essais.md](regie-essais.md).

## Lancer

Démonstration en local, les deux programmes d'un coup (réglages : `deploiement/demo.properties`, 12 lits, alertes
spontanées rares, escalade raccourcie) : `scripts/demo.sh`. Ou séparément, avec les réglages par défaut :

```bash
java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.app.Application      # le poste
java -cp "target/medical-monitoring.jar:target/lib/*" com.medmon.simulateur.Simulateur # appareils + régie
```

Ouvrir https://localhost:8444/. Au premier lancement, le compte `admin` est créé dans `config/admins.properties`
et son mot de passe affiché dans la console du simulateur. Autre compte :
`java -cp ... com.medmon.securite.OutilCompte <identifiant> config/admins.properties`.
Ces comptes sont **séparés** de ceux des soignants : un infirmier ne peut pas ouvrir la régie, un administrateur de la
simulation n'a pas de compte sur le poste.

| Clé | Défaut | Rôle |
| --- | --- | --- |
| `simulateur.regie` | `active` | `desactivee` retire le panneau |
| `simulateur.regie.port` | `8444` | |
| `simulateur.regie.adresse` | `127.0.0.1` | `0.0.0.0` en conteneur (publier le port sur un réseau de confiance seulement) |
| `simulateur.regie.comptes` | `config/admins.properties` | comptes administrateurs (PBKDF2) |
| `simulateur.regie.scenarios` | `scenarios` | dossier de scénarios `.scn` ajoutés à la bibliothèque |

## L'écran

- **Patients simulés** (gauche) : valeurs réellement envoyées, en violet si pilotées, en ambre pendant un épisode
  aléatoire, barrées si le capteur est débranché ; badges réseau coupé, figé, horloge décalée, scénario en cours.
  Cocher pour cibler plusieurs patients, cliquer pour piloter un patient. `Transférer` envoie le patient dans le premier lit
  libre du même service (faire d'abord sortir quelqu'un si tout est plein) : même séjour, autre chambre, autre moniteur. `En réanimation` ou
  `Vers l’USC` change de service ; la régie refuse si le service d'arrivée est plein.
- **En-tête, « Alertes spontanées »** : fréquence des épisodes au hasard pour toute l'unité, patients présents et à venir :
  habituelles (0,005, le défaut), rares (0,0002, pour une démonstration) ou aucune.
- **Contrôle direct** : pour chaque constante, sa plage normale et ses seuils critiques **pour ce patient** (« seuils
  adaptés à la pathologie » quand ils diffèrent de ceux par défaut, même calcul que le poste), une cible (curseur ou saisie), une durée de transition, `Appliquer`,
  `Auto` (rend la main au simulateur), épisode aléatoire ↑ ↓, débrancher le capteur. En dessous : appareil figé,
  coupures réseau, trame corrompue, valeur impossible, inondation, horloge déréglée, usurpations, fréquence des
  épisodes aléatoires.
- **Scénarios** : la bibliothèque, filtrée par famille, avec pour chacun ce que le poste **doit** montrer (`Attendu`).
  `Lancer sur la cible`, `Sur tous`, ou `Modifier` pour l'ouvrir dans l'éditeur.
- **Éditeur** : écrire un scénario, le vérifier (erreurs avec numéro de ligne, ou étapes lues), le lancer,
  l'enregistrer dans le navigateur, l'exporter ou l'importer en `.scn`.
- **Suivi** (droite) : scénarios en cours avec progression, `Arrêter` ou `Arrêter et normaliser` ; journal horodaté
  de chaque action (qui, sur quel patient, quoi) pour comparer avec l'heure d'apparition de l'alerte sur le poste.

## Le langage de scénario

Une action par ligne, précédée de l'instant depuis le lancement (`0`, `20s`, `1m30s`, `500ms`, ou `+5s` après la ligne
précédente ; sans instant, celui de la ligne précédente). `#` commente. Les boutons du panneau envoient ces mêmes lignes.

```
@titre     Arrêt cardiaque
@categorie urgence
@attendu   FC CRITIQUE ~3 s après 150 bpm, puis asystolie
0     FC 190 en 8s          # la FC monte à 190 en 8 s (rampe douce) puis y reste
8s    FC 0 en 4s
8s    PA 45/20 en 10s       # systolique et diastolique
25s   SPO2 coupe            # l'oxymètre ne capte plus
```

| Action | Effet |
| --- | --- |
| `FC 140 [en 30s]`, `FC +20`, `FC -15` | consigne absolue ou relative (FC, SPO2, PAS, PAD, FR, TEMP) |
| `PA 80/45 [en 1m]` | systolique et diastolique ensemble |
| `FC auto [en 10s]`, `tout auto [en 1m]` | retour progressif au simulateur automatique |
| `FC episode haut` / `bas` | épisode aléatoire comme le simulateur en produit seul |
| `SPO2 coupe`, `SPO2 retabli`, `tout coupe`, `tout retabli` | capteur débranché / rebranché |
| `FC brut 400` | une seule mesure brute, même impossible (capteur défectueux) |
| `silence`, `reprise` | appareil figé : connecté mais muet |
| `reseau coupe [20s]`, `reseau retabli` | coupure réseau (sans durée : jusqu'au rétablissement) |
| `ligne invalide`, `rafale 300` | trame corrompue, inondation |
| `horloge +2m`, `horloge -1m`, `horloge 0` | horloge de l'appareil déréglée |
| `usurpe patient PAT-002`, `usurpe appareil APP-999` | attaques par usurpation |
| `anomalies 0.01` | probabilité d'épisode aléatoire par mesure (0 : patient stable) |
| `normal [en 10s]` | tout revient à la normale (constantes, capteurs, réseau, horloge) |
| `note texte` | repère dans le journal |

## La bibliothèque livrée (29 scénarios)

| Famille | Scénarios |
| --- | --- |
| Urgences vitales | arrêt cardiaque (décès), arrêt puis réanimation, fin de vie lente jusqu'au décès, tachycardie brutale puis cardioversion, BAV complet, détresse respiratoire (embolie), choc septique, hémorragie interne, crise hypertensive |
| Dégradation lente | tout dérive sur 30 min |
| Fausses alertes | oxymètre déplacé, patient qui bouge, électrode décollée, valeur qui oscille autour du seuil, artefacts répétés, brassard mal posé |
| Pannes | capteur débranché, micro-coupure 4 s, coupure 45 s, appareil figé, capteur défectueux, horloge déréglée |
| Sécurité | trames corrompues, usurpation de patient, usurpation d'appareil, inondation |
| Charge et réglages | afflux (tous les patients en même temps), patients stables, patients instables |

## Vérifier automatiquement

`e2e/scenarios-regie.js` joue la bibliothèque contre le poste (un couloir par patient, en parallèle), lit les alertes
(`/api/alertes/recentes`) et les compteurs de rejet (`/api/sante`) et écrit un tableau attendu / observé :

```bash
NODE_TLS_REJECT_UNAUTHORIZED=0 node e2e/scenarios-regie.js <mdp infirmier> <mdp admin> target/regie/essais.md
SCENARIOS=capteur-deplace,electrode-decollee ...   # seulement certains scénarios
```

## Avec Docker

Avec `docker compose --profile simulateur`, la régie écoute dans son conteneur et n'est publiée que sur `127.0.0.1:8444` de l'hôte :
elle n'est pas joignable de l'extérieur, ce qui est le bon défaut sur un VPS. Le compte `admin` est créé au premier lancement
et gardé dans le volume `regie`. Y accéder par un tunnel SSH, ou par un nom public : [deploiement.md](deploiement.md), section 10.
Si la régie ne peut pas démarrer (certificat ou comptes absents), le simulateur l'écrit dans son journal et continue sans elle.
