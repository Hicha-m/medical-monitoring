# 24 h à 1 000 patients, avec accès interdits pendant la charge (MET-05, MET-12)

Du 2026-12-24 à 19 h 39 au 2026-12-25 à 19 h 55 (UTC). Les 15 premières minutes (démarrage) sont exclues : 24,0 h mesurées.

**Résultat.** 212 millions de mesures reçues (2 455/s), aucune abandonnée. 99 % arrivent à l'écran en 1 ms, la plus lente en 355 ms. La
mémoire ne monte pas. Les 71 024 tentatives d'accès interdit et les 3 millions de fausses mesures ont été refusées, sans ralentir
la surveillance.

![Latence maximale, mémoire et stockage par heure](longue-duree.svg)

## Conditions
- **Version testée** : `main` au commit `3e75271`, image Docker et `docker-compose.yml` de production. Les fonctions fusionnées ensuite
  (numéro de séquence, courbes ECG, alertes affichées avant la base, deux services) **ne sont pas couvertes**.
- **Machine** : mini PC, Ryzen 7 7735HS (16 threads), 22 Go, Linux 7.0. Poste limité à 2 cœurs et 1 Go de mémoire Java, PostgreSQL à 2 cœurs
  et 2 Go. Tout tourne sur cette machine : la latence ne compte aucun réseau réel.
- **Patients** : 1 060 lits simulés pour garder plus de 1 000 patients présents malgré les sorties (de 1 032 à 1 060). Un certificat par
  moniteur, admissions, sorties, pannes de capteurs et sauvegarde nocturne compris.
- **Écran** : un programme garde le flux temps réel ouvert, mesure chaque valeur reçue et, chaque minute, charge les mêmes données que la
  page et acquitte une alerte. Ce n'est pas un navigateur : l'affichage lui-même n'est pas mesuré.

## Longue durée (MET-05)
| Mesure | Résultat |
| --- | ---: |
| Mesures reçues | 212 078 528 |
| Abandonnées / échecs d'écriture | 0 / 0 |
| Latence p50 / p95 / p99 / p99,9 / max | 0 / 1 / 1 / 11 / 355 ms |
| Mesures affichées avec plus d'une seconde de retard | 0 |
| Mémoire Java toujours occupée | 100 à 118 Mo selon l’heure (130 sur les 16 dernières minutes), pente 0,05 Mo/h |
| Mémoire du conteneur du poste, début / fin / max | 478 / 560 / 665 Mo |
| CPU du poste / de PostgreSQL (100 % = 1 cœur) | 21 % / 5 % |
| Plus longue file d'écriture | 108 mesures (capacité : 300 000) |
| Base entière, début / fin | 8 Mo / 2,5 Go |
| Redémarrages, manques de mémoire | 0 |
| Sauvegarde de 3 h UTC | réussie en 63 s, restauration vérifiée |

- **Écrites** : le compteur n'avance qu'à la fin d'un lot. L'écart avec les mesures reçues oscille donc (26 à 206 dans le dernier quart),
  sans s'accumuler : au pire 26 mesures manquantes après 19 h, et aucune erreur d'écriture.
- **Stockage** : le détail atteint son budget de 1 Go en **18 h environ** (la documentation annonçait un jour), les résumés par minute sont élagués
  après 23 h. Les fichiers occupent 2,4 Go pour un budget de 2 Go, car le budget compte une taille estimée par ligne.
- **Démarrage** : pendant la première minute, exclue, la mesure la plus lente a mis 4,2 s (1 060 moniteurs connectés d'un coup).

## Sécurité sous charge (MET-12)
Un second programme, sur une autre adresse, attaque pendant les 10 dernières minutes de chaque heure (1 544 tours). Il connaît le pire :
un vrai moniteur, son patient, sa chambre et son séjour.

| Tentative | Essais | Acceptés |
| --- | ---: | ---: |
| Lire des données sans connexion | 15 440 | 0 |
| Lire avec une session inventée | 15 440 | 0 |
| Infirmier hors de son rôle (administration, audit, export, seuils) | 9 264 | 0 |
| Administrateur lisant des patients | 6 176 | 0 |
| Action envoyée depuis un autre site | 1 544 | 0 |
| Mot de passe deviné | 1 544 | 0 |
| Appareil sans certificat | 1 544 | 0 |
| Certificat signé par une autre autorité | 1 544 | 0 |
| Certificat révoqué | 1 544 | 0 |
| Mesures au nom d'un autre moniteur | 15 440 | 0 |
| Fausse sortie d'un patient (décès) | 1 544 | 0 |
| Déluge de 2 000 fausses mesures d'un coup | 3 088 000 mesures | 0 |

L'intrus envoyait toujours la valeur 213,37 : elle n'apparaît ni à l'écran, ni parmi les 633 455 alertes de la base.

| Surveillance | p50 | p99 | p99,9 | Max | CPU du poste (part de ses 2 cœurs) |
| --- | ---: | ---: | ---: | ---: | ---: |
| Minutes calmes (1 200) | 0 | 1 | 11 | 355 ms | 10,2 % |
| Minutes d'attaque (240) | 0 | 1 | 10 | 116 ms | 11,0 % |

Ce n'est pas un test de déni de service : un seul attaquant, environ 6 tours par minute.

## Défauts trouvés
Les deux premiers ont été corrigés le 2026-12-26, après l'essai : il n'a pas été rejoué avec la correction.

1. **L'écran se déconnecte au bout de 12 h.** La session expire (`web.sessionHeures=12`), le poste coupe le flux et la page renvoie à la
   connexion. C'est voulu pour la sécurité, mais un écran de surveillance laissé seul n'affiche et ne sonne plus tant que personne ne se
   reconnecte. C'est la cause des deux coupures relevées, à 12 h et 24 h pile. **Corrigé** :
   l'écran affiche et sonne encore, et demande le mot de passe pour agir ([ADR 0039](../adr/0039-ecran-apres-la-session.md)).
2. **SpO2 sous 50 % refusée.** Le simulateur descend un peu sous 50 % pour certains patients ; le poste juge la valeur invraisemblable et la jette (391
   mesures). **Corrigé** : le poste accepte de 1 à 100 %.
3. **Beaucoup d'alertes** : 633 455 en 24 h, soit environ 25 par patient et par heure. Ce taux vient des épisodes tirés par le simulateur, gardé
   volontairement. Il ne dit rien d'un vrai service.

## Limites de l'essai
- Une mise à jour automatique d'Ubuntu a arrêté le relevé des conteneurs et de la taille de la base entre 5 h 28 et 7 h 16 UTC. Le poste, la base, les
  moniteurs et l'écran n'ont pas été touchés, et leurs relevés sont complets.
- 24 h ne montrent pas une dérive plus lente, sur des semaines.

## Rejouer
```bash
e2e/longue-duree/lancer.sh demarrer 1060 87300
nohup e2e/longue-duree/lancer.sh suivre &        # arrête l'essai à la fin
node e2e/longue-duree/analyser.js target/longue-duree
```
Une valeur par heure : [longue-duree.csv](longue-duree.csv).
