# Tableau de décision chiffré

Chaque choix technique du projet est justifié ici, si possible par une mesure. Tous les chiffres viennent
des bancs d'essai du dépôt (paquet `com.medmon.banc`). Les résultats bruts sont dans [`docs/bancs/`](bancs/),
et la façon de les reproduire est expliquée en bas de page.

**Objectif fixé : 1000 patients surveillés en même temps.** Verdict : **atteint avec une large marge.**
Le programme tient 5000 appareils à 1 mesure/s (et 2000 appareils à 4 mesures/s). La latence p99 entre
l'appareil et l'écran est de 7 ms, pour 9 % du processeur et 450 Mo de mémoire.

Machine de mesure : 4 vCPU Intel Xeon 2,1 GHz, 15 Go de RAM, PostgreSQL 16 local, Java 21.
Le simulateur, la sonde et le serveur tournent **sur la même machine**. Les chiffres sont donc pessimistes
pour le serveur. CPU : part des 4 cœurs utilisée par le programme du poste de surveillance.

## 1. Synthèse

| # | Décision | Options comparées | Résultat mesuré | Choix | Statut |
| --- | --- | --- | --- | --- | --- |
| D-02 | Verrou du pipeline d'alertes | `synchronized` / `ReentrantLock` | 1000 appareils : **25** contre **1004** mesures/s enregistrées | `ReentrantLock` | Mesuré, corrigé |
| D-04 | Écriture de l'historique | une requête par mesure / file + lots | Base : 6 000 contre 86 000 mesures/s. Bout en bout à 5000 appareils : p99 12 ms contre 7 ms, CPU 13 % contre 9 % | Lots (`db.ecriture.mode=lots`) | Mesuré |
| D-06 | Taille des lots | 1 à 5000 | 500 : 86 000 mesures/s, p99 8 ms par lot (1000 : +3 % de débit, p99 ×2) | 500, attente max 200 ms | Mesuré |
| D-06 bis | Réécriture des lots par le pilote | `reWriteBatchedInserts` non / oui | 86 000 contre **126 000** mesures/s (+46 %) | Option disponible dans l'URL | Mesuré |
| D-05 | Taille du pool de connexions | 1 à 64 | Écriture directe : 6 800 (1) → 22 500 (8) → 26 900 (32) → 24 100 (64) | 8 (en mode lots, 1 seule sert à écrire) | Mesuré |
| D-01 | SGBD | PostgreSQL / SQLite | Les deux tiennent plus de 15 fois la charge visée (voir §2). Historique 10 min : p99 6,5 ms contre 3,3 ms | **PostgreSQL**, SQLite gardé en option | Mesuré + argumenté |
| D-03 | Un thread par appareil | threads système / virtuels | 5000 appareils : **4925** contre **21** threads système, p99 36 ms contre 7 ms | Virtuels | Mesuré |
| D-07 | Diffusion vers les navigateurs | écriture directe / une file par navigateur | Avec un navigateur figé : **0** mesure affichée et **8** reçues par seconde sur 1003, contre 1000 affichées, p99 4 ms | File par navigateur, déconnexion du navigateur trop lent | Mesuré |
| D-08 | Base en panne | bloquer / file bornée + réessai | Base arrêtée 30 s à 1000 appareils : 30 050 mesures en attente, **0 perdue**, rattrapage en moins de 15 s | File de 300 000 mesures (60 s à 5000/s), puis abandon des plus anciennes | Testé |
| D-11 | Connexion des appareils | TLS persistante / une connexion TLS par mesure | 0,01 contre **6,4 ms de CPU par mesure** (×600). À 1000 mesures/s, il faudrait 6,4 cœurs | Persistante | Mesuré |
| D-12 | Format des messages | une ligne par mesure / un message groupé par patient | 1000 patients, 6 paramètres à fréquences différentes : 2258 contre 1000 messages/s, 155 contre 100 Ko/s, CPU 0,6 % contre 0,55 % d'un cœur | Une ligne par mesure (gain réel mais négligeable, voir §3) | Mesuré |
| D-09 | Limites de la réception | aucune / bornées | Testé : connexion de trop refusée, ligne de plus de 1024 caractères rejetée sans couper l'appareil | 10 000 connexions, 1024 caractères | Testé |
| D-10 | Appareil muet | attendre indéfiniment / délai d'inactivité | Testé : connexion fermée après le délai, l'appareil se reconnecte | 10 s (10 mesures manquées) | Testé |
| D-13 | Socle logiciel | Java sans framework / Spring Boot | Démarrage 0,64 s, 105 Mo de RAM au repos, 1,5 Mo de dépendances (pilote PostgreSQL), 4000 lignes | Java sans framework | Consigne du professeur, chiffres à l'appui |
| D-14 | Temps réel vers la page | SSE / WebSocket / interrogation périodique | SSE : p99 7 ms à 5000 mesures/s | SSE | Argumenté (§4) |
| D-15 | Interface | HTML + JS / Swing | — | HTML + JS | Décidé avec l'équipe (§4) |
| D-16 | Algorithme de Nagle sur le flux SSE | activé (défaut du JDK) / désactivé (`web.tcpNoDelay`) | Latence max 45 → 14 ms à 1000 appareils ; p99 17 → 9 ms et max 55 → 25 ms à 2000 × 4 Hz ; neutre à 5000 | Désactivé | Mesuré (§3 bis) |
| D-18 | Seuils des 5 nouveaux paramètres | — | Plage normale : fiches-ide.fr ; seuils critiques : note 3 du score NEWS2 (SpO2 ≤ 91 %, PAS ≤ 90, FR ≤ 8 ou ≥ 25, T ≤ 35 °C) | Voir `config.properties` | Sources cliniques, ADR 0013 ; origine de chaque valeur : [seuils.md](seuils.md) |
| D-19 | Fréquence des paramètres | tout à 1 Hz / fréquence propre (FC, SpO2 1 s ; FR 4 s ; PA 30 s ; T 60 s) | 1000 patients : 6 000 contre **2 300 mesures/s** (÷ 2,6), p99 2 ms dans les deux cas, CPU 8,6 contre 6,9 %, base 101 contre 39 Go/jour | Fréquence propre | Mesuré (§3 ter) |
| D-20 | Conservation des mesures | tout garder / purge seule / brutes 24 h + résumé par minute | 1000 patients : 212 o par mesure, **42 Go/jour** sans limite ; résumé 10 min en 1,2 s, purge 500 000 lignes/s ; régime stable ≈ 90 Go (24 h brutes + 30 j de résumés) | Brutes 24 h + résumés 30 j, **remplacé** par des budgets de place (D-23) puis des blocs (D-26) | Mesuré, ADR 0014, 0016 et 0018 |
| D-17 | Contrôles des mesures | aucun / horloge + plage + débit + attache patient + révocation | Aucun surcoût visible à 5000 appareils (p99 27 ms avant, 29–35 ms après, même machine) | Activés | Mesuré, ADR 0012 |
| D-21 | Où mettre le panneau de régie | dans le poste (rôle admin) / dans le simulateur (comptes séparés) / fichiers en ligne de commande | Dans le poste, les mesures inventées ne passeraient ni par le TLS mutuel ni par les contrôles, et la porte resterait en production | **Simulateur, port 8444, 127.0.0.1** | Argumenté, ADR 0015 |
| D-22 | Valeurs de base des patients simulés | SpO2 95–99 ±0,6, FR 13–18 ±1, PAS 110–132 ±3, FC 65–85 / SpO2 96,5–99 ±0,4, FR 14,5–18 ±0,5, PAS 114–128 ±2, FC 68–85 | Patients **sans épisode**, alertes par patient et par heure : SpO2 **6,7**, FR **3,1**, PAS 0,07, FC 0,02 (plus de 9 000/h à 1000 patients) contre **≤ 0,002** | Nouvelles bases | Mesuré, `PatientsStablesTest` |
| D-23 | Format de stockage d'une mesure | ligne complète + B-tree (212 o) / ligne compacte + BRIN seul (52 o) | Place ÷ 4 ; historique 10 min : 1,5 ms (B-tree) contre ≈ 100 ms (BRIN), au-delà de 10 min on lit les résumés | **Compact + BRIN**, résumés minute et heure, budgets `limiteBrutes=1Go`, `limiteTotale=2Go` | Mesuré, ADR 0016, `scripts/banc-stockage.sql` |
| D-24 | D'où viennent l'identité et les séjours | dans chaque mesure / fichier au démarrage / API HTTP / messages SIH sur le TLS mutuel | Seule la dernière garde l'ordre « admission avant mesures » et la sécurité du certificat sans nouvelle porte | **Messages SIH (CN=SIH)** | Argumenté, ADR 0017 |
| D-25 | Seuils selon la pathologie | mêmes seuils pour tous / seuils par pathologie | Patients stables de chaque pathologie jugés avec les seuils par défaut : un BPCO à 91 % sonne en permanence ; avec ses seuils : < 0,01 alerte/patient/h pour les 16 cas, en début comme en fin de séjour | **Par pathologie**, ajustements bornés aux seuils par défaut | Mesuré, `PathologiesStablesTest` |
| D-26 | Quelles mesures garder, sous quelle forme | une ligne par mesure (52 o) / bande morte / **blocs d'une minute** (4 o par mesure + en-tête) ; bilan à pas fixe / **à ≈ 200 points** | Blocs : **6,5 o/mesure** (PG, 151 o par bloc), 1,3 Go/jour à 1000 patients au lieu de 10 ; historique 10 min ≈ 9 ms au lieu de ≈ 100 ms ; contexte d'alerte ≈ 5 Ko ; bilan ≈ 9 Ko par séjour | **Blocs**, détail = séjour + 48 h, contexte ±5 min et bilans gardés à vie | Mesuré, ADR 0018, `LongTermeTest` |
| D-27 | Comment la page récupère les courbes au chargement | une requête `/api/historique` par carte et paramètre / **une réponse pour tous les patients, en mémoire** | 170 patients, 150 ms de latence : écran complet 0,9 à 17,9 s (≈ 1 040 requêtes) contre 0,76 à 0,87 s (≈ 60) ; 200 patients en 12 Ko gzip | **`/api/recentes` (`FenetreRecente`)**, requêtes de démarrage en parallèle | Mesuré, [performances.md](performances.md) |
| D-28 | Qui a le droit de quoi | mêmes droits pour tous / **trois rôles fixes** / rôles modifiables | Chaque rôle essayé sur chaque route : 13 routes cliniques fermées à l'administrateur, administration fermée aux soignants | **Infirmier, médecin, administrateur** ; l'administrateur ne voit aucun patient | Testé, ADR 0019, `RolesTest` |
| D-29 | Bloquer un appareil volé | liste lue au démarrage / CRL / OCSP / **registre en base, modifiable en marche** | Connexion ouverte coupée en 13 ms, aucun autre appareil touché ; avant : redémarrage du poste | **Registre du poste** | Mesuré, ADR 0020, `TlsMutuelTest` |
| D-30 | Données au repos | en clair / `pgcrypto` / **AES-256-GCM dans le programme** / LUKS | Table lue directement : aucun nom, NIR, adresse ni antécédent lisible, sur PostgreSQL et SQLite | **Identités chiffrées partout**, LUKS en plus sur le serveur | Testé, ADR 0021, `ContratChiffrement` |
| D-31 | Sauvegarde | `pg_dump` sans contrôle / **`pg_dump` chiffré, restauré et comparé à chaque fois** / WAL continu | Sauvegarde pendant l'écriture : 12 tables, lignes identiques après restauration, 1 s pour une petite base ; fichier modifié d'un octet refusé | **Vérifiée à chaque fois**, 14 gardées | Testé, ADR 0022, `scripts/essai-exploitation.sh` |
| D-32 | Savoir que le poste est tombé | page d'état locale / **contrôle depuis une autre machine** | Base arrêtée : `/api/sante` passe à 503 en moins de 22 s, revient à 200 après la reprise | **Une autre machine toutes les 5 min**, GitHub Actions (30 min) en secours | Testé, ADR 0022, [supervision.md](supervision.md) |
| D-33 | Que faire d'une alerte sans réponse | rien / relance dans chaque navigateur / **escalade sur le poste** (rappel, puis médecin) ; un son par alerte / **un seul motif, le plus grave** | 9 cas dans `EscaladeTest` : un seul passage par niveau, aggravation, base en panne, redémarrage. Démonstration (20 s / 45 s) : voir le rapport du parcours. Délais par défaut 60/180 s et 300/900 s : choisis, pas validés cliniquement | **Escalade sur le poste**, arrêtée par l'acquittement | Testé, ADR 0023 |
| D-34 | Interopérabilité | bibliothèque HAPI embarquée / serveur FHIR complet / **lecture seule écrite à la main** | Réponses réelles pour 170 patients passées dans le validateur HAPI FHIR et l'analyseur HAPI HL7 v2 ; 2 défauts trouvés et corrigés (appareil vide, même patient dans deux lits du simulateur) | **Lecture seule**, FHIR R4 et ORU^R01 | Vérifié, [interoperabilite.md](interoperabilite.md) |
| D-35 | Alertes spontanées pendant la démonstration | défaut (0,005) / **réglage « Rares » (0,0002)** / aucune | 169 patients : 54 alertes/min par défaut (81 en 90 s), 1,5/min en « Rares » (4 en 165 s) ; pour 12 lits, environ une toutes les 15 s contre une toutes les 10 min | **Défaut inchangé** ; « Rares » dans `demo.properties` et dans la régie | Mesuré |
| D-36 | Régler les seuils d'un patient | configuration seulement / par service / **par séjour, par le médecin** | Réglage gardé après redémarrage et recensement, refusé si la base est en panne, vu sur l'autre écran sans recharger ; saisies incohérentes refusées par la page et par le serveur | **Par séjour**, limite critique non supprimable | Testé, ADR 0025 |
| D-37 | Couleur d'une alerte | sens de l'écart / **gravité** | Avant : SpO₂ à 78 % (critique) en orange, FC à 105 (avertissement) en rouge | **Gravité** (rouge, jaune, bleu), doublée d'un signe et d'un mot | Choisi avec hicham sur maquette, ADR 0026 |
| D-38 | Régler les seuils de tout le service | fichier de configuration / **écran « Seuils », par le médecin** | L'écran annonce le nombre de patients touchés avant d'enregistrer ; le parcours vérifie que c'est le nombre réel ; un seul événement envoyé aux écrans | **À l'écran**, sans toucher aux seuils d'une maladie ni d'un patient | Testé, ADR 0027 |
| D-39 | Mesure en double, en retard, ou d'un autre appareil | tout accepter / numéro de séquence / **ordre tenu par le poste, un appareil par patient admis** | Recette DEV rejouée contre le vrai poste : 3 défauts avant, 0 après | **Ordre tenu par le poste**, protocole inchangé | Testé, ADR 0028, [recette.md](recette.md) |
| D-40 | Réseau des conteneurs | un seul / **base à part, sans sortie** / un par paire | Matrice de 10 accès essayés depuis chaque conteneur : 3 écarts avant, 0 après | **Deux réseaux** | Testé, ADR 0029, `scripts/verifier-reseau.sh` |
| D-41 | Deuxième patient sur un lit occupé | clore l'ancien séjour / refuser et oublier / **refuser, garder en attente, un soignant tranche** / délai | 9 cas de `RegistreSejoursTest` et un parcours sur le vrai poste : aucun des deux patients ne cesse d'être surveillé | **Refus avec attente** | Testé, ADR 0030 |
| D-42 | État des moniteurs | table / **déduit à chaque demande** | Les cinq états obtenus à la suite sur de vraies connexions TLS | **Déduit** | Testé, ADR 0031 |
| D-43 | Compter les mesures perdues | heure de mesure seule / **numéro par moniteur** (jusqu'à 2 147 483 647, puis 1) avec l'heure d'allumage | 1000 patients : 0 perte en 30 s de charge normale ; coupure de 20 s : **43 764 mesures comptées**, soit 18,8 s de débit normal, sans doublon | **Protocole v2**, v1 toujours lue | Mesuré, ADR 0032, `SuiviSequencesTest` |
| D-44 | Ordre entre l'affichage d'une alerte et son écriture | écrire puis afficher / **afficher, puis écrire dans un autre thread** | Table des alertes bloquée 3 s : alerte à l'écran en **3 009 ms** contre **6 ms** au pire. 500 alertes au même instant : max 96 contre 23 ms | **Afficher d'abord** | Mesuré, ADR 0033, `scripts/banc-alertes.sh` |
| D-45 | Courbes ECG et pouls | tout diffuser / enregistrer / calculer dans le navigateur / **à la demande, un morceau toutes les 128, 256 ou 512 ms** | 1000 patients, p99 des mesures et CPU : sans courbes 1 ms et 6,1 % ; 512 ms : 1 ms et 9,7 % ; **256 ms : 1 ms et 11,3 %** ; 128 ms : 3 ms et 16,1 %. Enregistrer : ≈ 16 Go/jour (estimé) | **À la demande, 256 ms**, rien en base | Mesuré ([`charge.csv`](bancs/charge.csv), essais `ondes-*` de 25 s), ADR 0035 |
| D-46 | Export du bilan patient | CSV / PDF par bibliothèque / impression du navigateur / **PDF écrit par le poste** | Médecin 200, infirmier 403, export au journal d'audit ; aucune dépendance ajoutée | **PDF écrit par le poste**, mêmes droits que FHIR | Testé, ADR 0036 |
| D-47 | Quels services simuler | USC seule / réanimation seule / **les deux, un seul poste** / un poste par service | Un mois accéléré à 20 lits sans patient perdu ni lit partagé ; 7 maladies de réanimation : moins d'une alerte pour 100 patients stables par heure | **Deux services**, alertes jamais filtrées | Testé, ADR 0037 |
| D-48 | Mesure reçue avant l'admission du patient | retenir la mesure jusqu'à l'admission / attendre la mesure suivante / **alerter tout de suite, puis rejuger la dernière mesure dès que ses seuils arrivent** | Vu au démarrage : tension 140,15 jugée avec le seuil par défaut (140) au lieu de 165, 80 ms avant l'admission, fausse alerte de 30 s (la tension suivante). Elle se ferme maintenant dès l'admission. Retenir la mesure aurait retardé une vraie alerte | **Alerter tout de suite, puis rejuger** | Testé (`RegistreSejoursTest`), ADR 0017 |
| D-49 | Écran de surveillance à la fin des 12 h de session | session sans fin / prolongée à chaque action / compte d'écran partagé / **affichage et alarme gardés, actions refusées** | Essai de 24 h : écran éteint à 12 h et 24 h | **Affichage et alarme gardés**, mot de passe redemandé sur place pour agir | Testé (`RolesTest`, `AuthentificationTest`), ADR 0039 |
| D-50 | SpO2 la plus basse acceptée | 50 % / 0 % / **1 %** | Essai de 24 h : 391 mesures de patients en agonie refusées, donc ni affichées ni jugées. 0 % veut dire « pas de pouls trouvé » : le capteur, pas le patient | **1 %** : une valeur très basse est imprécise, mais elle doit alerter | Testé (`ControlesMesuresTest`) |

## 2. Base de données (D-01, D-04, D-05, D-06)

Médianes de 3 répétitions, table vide à chaque essai ([`bancs/persistance.csv`](bancs/persistance.csv)).

| Essai | PostgreSQL | SQLite (WAL) |
| --- | --- | --- |
| Écriture directe, 1 écrivain | 5 975 mesures/s | 27 434 mesures/s |
| Écriture directe, 1000 écrivains (= 1000 appareils) | 19 351 mesures/s | 31 425 mesures/s |
| Lots de 500 | 86 443 mesures/s (p99 8,2 ms par lot) | 74 014 mesures/s (p99 15,9 ms) |
| Lots de 500, durabilité maximale (`synchronous=FULL` pour SQLite) | 86 443 (déjà le réglage par défaut) | ≈ 86 000 mesures/s |
| Remplir 1 h de 1000 patients (3,6 M mesures) | 84 338 mesures/s | 49 967 mesures/s |
| Historique d'un patient, 10 min (600 points) | p50 1,5 ms, p99 6,5 ms | p50 2,0 ms, p99 3,3 ms |
| Historique d'un patient, 1 h (3600 points) | p50 18 ms, p99 88 ms | p50 11 ms, p99 33 ms |
| Taille sur disque pour 1 h de 1000 patients | 822 Mo | 413 Mo |
| Bout en bout, 5000 appareils | p99 7 ms, file d'écriture max 19 | p99 13 ms, file d'écriture max 338 |

**Lecture.** La charge visée est de 1000 à 5000 mesures/s (1000 patients, 1 à 5 paramètres). Avec l'écriture
par lots, **les deux SGBD tiennent plus de 15 fois cette charge**. La performance ne permet donc pas de
départager. On garde PostgreSQL pour trois raisons :

1. **Accès concurrent** : plusieurs programmes (poste de surveillance, écrans, outils d'analyse) peuvent lire
   et écrire en même temps. SQLite n'accepte qu'un écrivain à la fois, sur la même machine.
2. **Montée en volume** : 822 Mo par heure, c'est 20 Go par jour pour 1000 patients à 1 Hz, au format de ce banc. La
   conservation et les blocs ont réglé ce point depuis (D-23, D-26) ; PostgreSQL garde en réserve le partitionnement par jour.
3. **Exploitation** : sauvegarde à chaud, réplication et droits par utilisateur, utiles pour des données de santé.

SQLite reste disponible (`db.type=sqlite`) : pas de serveur à installer, idéal pour une démonstration.
Comme toute la persistance passe par des interfaces, changer de SGBD revient à changer une ligne de configuration.

**Ce qui décide vraiment, c'est la méthode d'écriture.** Le même PostgreSQL passe de 6 000 à 86 000 mesures/s
(×14) quand on écrit par lots de 500 au lieu d'une requête par mesure.

**Taille des lots.** Au-delà de 500, le débit ne gagne presque plus rien (+3 % à 1000), mais chaque lot met
deux fois plus longtemps. 500 est le coude de la courbe. L'attente maximale de 200 ms borne le retard
d'écriture quand il y a peu d'appareils. L'affichage, lui, n'attend jamais la base.

**Taille du pool.** En écriture directe, le débit plafonne vers 16 à 32 connexions, puis baisse (contention dans
PostgreSQL). En mode lots, un seul écrivain utilise une connexion, et les autres servent aux alertes et aux
lectures d'historique. 8 est largement suffisant.

## 3. Charge de bout en bout (D-02, D-03, D-07, objectif 1000 patients)

Le vrai programme (`Application`) tourne seul. La sonde simule les appareils (TLS) et lit le flux SSE comme
le tableau de bord. Elle mesure le délai entre l'horodatage de la mesure et sa réception sur le flux.
Chaque essai dure 40 s après 15 s de chauffe ([`bancs/charge.csv`](bancs/charge.csv)).

| Essai | Appareils × fréquence | Mesures/s | Affichées/s | Écrites en base/s | Latence p50 / p99 / max | CPU | Mémoire | Threads système |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Par défaut | 100 × 1 Hz | 100 | 100 | 100 | 1 / 2 / 4 ms | 2,2 % | 70 Mo | 21 |
| Par défaut | 500 × 1 Hz | 501 | 499 | 499 | 0 / 4 / 44 ms | 2,7 % | 142 Mo | 21 |
| **Par défaut** | **1000 × 1 Hz** | **1004** | **999** | **998** | **0 / 4 / 44 ms** | **3,6 %** | **170 Mo** | **21** |
| Par défaut | 2000 × 1 Hz | 2001 | 1999 | 1996 | 0 / 2 / 36 ms | 5,3 % | 180 Mo | 21 |
| Par défaut | 5000 × 1 Hz | 5002 | 4996 | 5002 | 1 / 7 / 30 ms | 8,9 % | 447 Mo | 21 |
| Par défaut | 1000 × 4 Hz | 4005 | 3999 | 4017 | 1 / 5 / 40 ms | 6,9 % | 206 Mo | 21 |
| Par défaut | 2000 × 4 Hz | 8017 | 7990 | 8009 | 1 / 7 / 35 ms | 11,6 % | 293 Mo | 21 |
| Écriture directe | 1000 × 1 Hz | 998 | 998 | (directe) | 0 / 16 / 45 ms | 4,7 % | 168 Mo | 20 |
| Écriture directe | 5000 × 1 Hz | 5009 | 4995 | (directe) | 1 / 12 / 57 ms | 13,1 % | 460 Mo | 20 |
| Threads système | 1000 × 1 Hz | 1002 | 1001 | 1004 | 0 / 40 / 47 ms | 3,3 % | 167 Mo | 1021 |
| Threads système | 5000 × 1 Hz | 4843 | 4837 | 4837 | 1 / 36 / 60 ms | 10,6 % | 358 Mo | 4925 |
| SQLite | 1000 × 1 Hz | 1001 | 999 | 998 | 0 / 3 / 43 ms | 3,8 % | 195 Mo | 21 |
| SQLite | 5000 × 1 Hz | 5008 | 5002 | 4996 | 1 / 13 / 41 ms | 10,2 % | 442 Mo | 21 |
| Diffusion synchrone + 1 navigateur figé | 1000 × 1 Hz | 1003 envoyées, **8 reçues** | **0** | 0 | — | 0,2 % | 165 Mo | 21 |
| File par navigateur + 1 navigateur figé | 1000 × 1 Hz | 1005 | 1000 | 1009 | 0 / 4 / 44 ms | 3,7 % | 167 Mo | 21 |

Les écarts de 0,1 à 0,5 % entre « envoyées » et « affichées » viennent de la fenêtre de mesure : les mesures
en vol au début et à la fin ne sont pas comptées. Aucune mesure n'est abandonnée (compteur `mesuresAbandonnees` à 0).

**D-02, la découverte majeure.** Le MVP s'effondrait à 1000 appareils : 25 mesures/s enregistrées sur 1000,
et des centaines d'erreurs « aucune connexion disponible ». La cause : un bloc `synchronized` autour de
l'écriture des alertes. En Java 21, un thread virtuel qui attend à l'intérieur d'un `synchronized` bloque
aussi son thread porteur. Il n'y a que 4 porteurs (un par cœur) : tous se bloquaient. Remplacer ce bloc par un
`ReentrantLock` (une seule ligne de logique) fait passer le débit de 25 à 1004 mesures/s, mesuré dans les
mêmes conditions.

**D-03, threads virtuels.** Avec des threads système, il faut un thread par appareil : 4925 threads pour 5000
appareils (environ 1 Mo de pile réservée chacun), et une latence p99 cinq fois plus élevée (36 ms contre 7 ms)
à cause de l'ordonnanceur. Avec des threads virtuels, 21 threads système suffisent, quel que soit le nombre d'appareils.

**D-07, un navigateur lent ne doit bloquer personne.** Avec l'ancienne diffusion synchrone, un seul onglet
figé (ou un réseau Wi-Fi saturé) bloque la réception de **tous** les appareils : 8 mesures traitées par
seconde sur 1003, et plus aucune alerte. C'est le scénario le plus dangereux du projet. Avec une file par
navigateur, le navigateur figé est déconnecté et les autres ne voient aucune différence (p99 4 ms).

**D-12, une ligne par mesure ou un message groupé par patient ?** Mesuré avec 6 paramètres à des fréquences
réalistes : fréquence cardiaque et SpO2 chaque seconde, respiration toutes les 4 s, tension toutes les 5 min,
température toutes les 15 min ([`bancs/protocole.csv`](bancs/protocole.csv)). Le groupement divise par 2,3 le
nombre de messages et réduit de 36 % les octets, mais le CPU ne baisse que de 10 %, et il ne représente de
toute façon que 0,6 % d'un cœur. On garde **une ligne par mesure** :
- en vrai, la fréquence cardiaque, la tension et la température viennent souvent d'**appareils différents**.
  Grouper suppose un boîtier au chevet qui rassemble tout, et qui retarde les mesures pour les aligner ;
- une alerte doit partir tout de suite. Avec un message groupé, la mesure la plus rapide attend les autres ;
- le serveur tient déjà 5000 messages/s pour 9 % du CPU : le gain ne change rien à la capacité.
Si un jour le réseau devient le goulot (liaison radio lente, par exemple), le format groupé est prêt et mesuré.

## 3 bis. Les données arrivent-elles le plus vite possible ? (D-16)

Dans tous les essais du §3, la latence **maximale** restait entre 30 et 60 ms alors que la médiane était de 0 à 1 ms.
Une valeur proche de 40 ms est la signature de l'algorithme de Nagle combiné à l'accusé de réception différé :
le serveur HTTP du JDK garde un petit événement SSE tant que le précédent n'est pas acquitté, et le navigateur
retarde cet accusé jusqu'à 40 ms. Essai A/B, même machine (4 cœurs), 20 s après 8 s de chauffe :

| Essai | Mesures/s | Nagle activé p50 / p99 / max | Nagle désactivé p50 / p99 / max |
| --- | --- | --- | --- |
| 100 × 1 Hz | 100 | 1 / 3 / 5 ms | 1 / 3 / 5 ms |
| 1000 × 1 Hz | 1000 | 1 / 5 / **45 ms** | 1 / 4 / **14 ms** |
| 2000 × 4 Hz | 8000 | 1 / **17** / **55 ms** | 1 / **9** / **25 ms** |
| 5000 × 1 Hz (40 s après 15 s) | 5000 | 2 / 29 / 81 ms | 2 / 35 / 66 ms |

À 5000 appareils, les paquets se regroupent d'eux-mêmes et la limite vient du CPU de cette machine, plus lente que
celle du §3 (p99 27 ms avec le code d'avant ce tour, même machine). Les deux lignes « 5000 » à 8 s de chauffe du CSV
ne sont pas à retenir : 5000 négociations TLS n'étaient pas terminées au début de la mesure.

Le reste du trajet : l'appareil envoie dès la mesure prise (Nagle désactivé aussi côté appareil), le pipeline
diffuse **avant** d'évaluer les alertes et d'écrire en base, et le navigateur affiche le chiffre à l'arrivée de
l'événement. Seule la courbe a un intervalle de retard, voulu pour la fluidité ([fluidite-affichage.md](fluidite-affichage.md)).
Les délais de confirmation des alertes (3 s critique, 10 s sinon) sont un choix clinique contre les fausses alertes,
pas une lenteur du transport.

## 3 ter. Six paramètres par patient (D-19)

Chaque appareil simulé est un moniteur multiparamètre (ADR 0013). Même banc que le §3 bis, 20 s après 8 s de chauffe.

| Essai | Patients | Mesures/s | Latence p50 / p99 / max | CPU | Mémoire |
| --- | --- | --- | --- | --- | --- |
| FC seule | 2000 | 2 002 | 0 / 1 / 15 ms | 9,1 % | 223 Mo |
| 6 paramètres, fréquences propres | 1000 | 2 307 | 0 / 2 / 8 ms | 6,9 % | 205 Mo |
| 6 paramètres, fréquences propres | 2000 | 4 602 | 0 / 2 / 15 ms | 10,5 % | 263 Mo |
| 6 paramètres, tout à 1 Hz | 1000 | 6 007 | 0 / 2 / 16 ms | 8,6 % | 218 Mo |
| 6 paramètres, tout à 1 Hz | 2000 | 12 030 | 0 / 3 / 25 ms | 14,5 % | 262 Mo |

Le serveur tiendrait aussi « tout à 1 Hz ». La vraie différence est ailleurs : 2,6 fois moins de lignes en base
(195 octets par mesure, index compris : 39 Go par jour au lieu de 101 à 1000 patients), de réseau et d'événements
envoyés aux écrans, pour une information identique (une tension ne change pas d'une seconde à l'autre).

## 3 quater. Taille de la base dans le temps (D-20)

Mesuré par `scripts/banc-conservation.sql` : une heure de mesures de 1000 patients au rythme réel (8,4 millions de
lignes, 1,78 Go), puis les requêtes exactes de la conservation.

| Mesure | Résultat |
| --- | --- |
| Poids d'une mesure brute (table + clé + index patient/type/date + BRIN) | 212 octets → ≈ 42 Go par jour |
| Index BRIN sur l'horodatage | 40 Ko |
| Résumer 10 minutes (60 000 résumés) | 1,2 s |
| Supprimer 275 000 mesures par lots de 5000 | 0,55 s |
| Poids d'un résumé par minute | 184 octets → ≈ 1,6 Go par jour |

Sans conservation, le disque d'un VPS de 100 Go est plein en moins de 3 jours. Avec les valeurs de l'époque
(24 h de brutes, 30 jours de résumés), la base se stabilisait vers 90 Go à 1000 patients, 9 Go à 100. Ces chiffres datent
d'avant le stockage par blocs : aujourd'hui une mesure pèse 6,5 octets et la place des mesures est bornée à 2 Go par défaut
([ADR 0016](adr/0016-stockage-compact-et-budgets.md), [ADR 0018](adr/0018-donnees-long-terme.md)).

## 4. Choix argumentés (non départagés par une mesure)

**D-13, Java sans framework.** C'est la consigne du professeur. Les chiffres montrent qu'elle ne coûte rien
en performance : démarrage en 0,64 s, 105 Mo au repos, et pour seules dépendances d'exécution les pilotes JDBC
(PostgreSQL et SQLite). Pour un projet pédagogique, tout le code réseau, TLS, HTTP et SSE est lisible et expliqué.

**D-14, SSE plutôt que WebSocket ou interrogation périodique.** Le flux va dans un seul sens (serveur → écran),
ce qui est exactement le cas d'usage de SSE. SSE passe par HTTPS standard, se reconnecte tout seul et ne
demande aucune bibliothèque, ni côté Java (le `HttpsServer` du JDK suffit) ni côté navigateur (`EventSource`).
WebSocket demanderait d'implémenter le protocole à la main pour un échange bidirectionnel inutile. L'interrogation
périodique ajoute en moyenne une demi-période de retard (500 ms si on interroge chaque seconde, contre 7 ms
mesurés avec SSE), et une requête complète à chaque fois, même sans nouveauté.

**D-15, HTML + JS plutôt que Swing.** Décidé avec l'équipe : interface moderne, affichable sur n'importe quel
écran du service sans rien installer, et le même serveur sert la page et le flux.

**D-11, TLS persistante.** Mesurée (§1). C'est aussi la raison pour laquelle les appareils n'envoient pas une
requête HTTPS par mesure : refaire la négociation TLS coûte 600 fois plus de CPU que d'envoyer une ligne.

## 5. Robustesse : scénarios testés

| Scénario | Comportement attendu | Résultat | Où |
| --- | --- | --- | --- |
| Base arrêtée 30 s sous 1000 appareils | Affichage et alertes continuent, mesures mises en attente puis écrites | 30 050 en attente, 0 perdue, 60 754 reçues = 60 754 en base | [bancs/robustesse.md](bancs/robustesse.md) |
| Base en panne plus de 60 s à 5000/s | Les plus anciennes mesures sont abandonnées et comptées, sans bloquer | Test `EcrivainParLotsTest.filePleineAbandonneLesPlusAnciennesSansBloquer` | tests |
| Navigateur figé | Déconnecté, les autres ne sont pas ralentis | 1000 affichées/s, p99 4 ms | banc de charge + `DiffuseurSseTest` |
| Trop de navigateurs (`sse.clientsMax`) | Connexion refusée | `DiffuseurSseTest.refuseAuDelaDuNombreMaximalDeClients` | tests |
| Appareil muet | Connexion fermée après `reception.delaiInactiviteMs` | `ServeurReceptionTest.appareilMuetEstDeconnecte...` | tests |
| Trop d'appareils | Connexion refusée au-delà de `reception.connexionsMax` | `ServeurReceptionTest.refuseAuDela...` | tests |
| Ligne trop longue ou invalide | Ligne rejetée, appareil toujours connecté | `ServeurReceptionTest` | tests |
| Configuration erronée | Refus de démarrer, avec la liste de toutes les erreurs | `ConfigurationTest` | tests |
| Arrêt du programme | Les mesures en attente sont écrites avant de quitter | `EcrivainParLotsTest.closeEcritCeQuiReste` | tests |

**Alertes pendant une panne de base.** Une alerte qui s'ouvre ou se ferme pendant la panne est affichée, gardée en
mémoire, puis réécrite dès que la base répond (essai chaque seconde, ADR 0012,
`PipelineTraitementTest.alerteOuverteEtFermeePendantUnePanne…`). Limite restante : si le poste s'arrête avant le retour
de la base, les alertes en attente sont perdues ; `/api/sante` les signale (`ALERTES_NON_ENREGISTREES`).

## 6. Tout est réglable

Toutes les valeurs ci-dessus sont des clés de [`config.properties`](../src/main/resources/config.properties),
commentées et renvoyant à ce tableau (D-xx). Elles se surchargent par un fichier
(`java ... Application mon-service.properties`) ou par variable d'environnement (`MEDMON_DB_POOL_TAILLE=16`).
Au démarrage, toutes les clés sont vérifiées et le programme refuse de démarrer en listant toutes les erreurs.
L'état du programme en marche est consultable sur `https://localhost:8443/api/sante` : appareils connectés,
mesures reçues, écrites, en attente, abandonnées, navigateurs trop lents, mémoire, CPU.

## 7. Reproduire les mesures

```bash
./scripts/generer-certificat.sh && docker compose -f docker-compose.dev.yml up -d && mvn package
CP="target/medical-monitoring.jar:target/lib/*"
java -cp "$CP" com.medmon.banc.BancPersistance     # §2, environ 5 min par passage
java -cp "$CP" com.medmon.banc.BancTls             # D-11
java -cp "$CP" com.medmon.banc.BancProtocole       # D-12
./scripts/campagne-charge.sh                       # §3, environ 20 min
./scripts/banc-charge.sh mon-essai 1000 1000 db.pool.taille=4   # un essai avec ses propres réglages
```

Les bancs ajoutent leurs lignes aux CSV de `docs/bancs/`. Pour comparer une nouvelle idée, il suffit de lancer
un essai avec la clé modifiée et d'ajouter une ligne à ce tableau.
