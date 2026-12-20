# Performances : ce qui ralentit l'affichage des patients

Question de départ (hicham, 20/12/2026) : « la prise d'information des patients n'est pas performante, est-ce
la connexion ? Je veux savoir chaque élément qui fait ralentir l'application. »

Méthode : on mesure le chemin complet, de l'appareil à l'écran, élément par élément, avant et après chaque
correction, sur la même machine (conteneur de développement, 4 cœurs, PostgreSQL 16, Chromium).
La latence d'Internet est simulée dans le navigateur (0 ms = même machine, 40 ms ≈ fibre + Cloudflare,
150 ms ≈ 4G ou serveur lointain). Le VPS réel se mesure avec le workflow « Profilage du VPS » (section 4).

## 1. Verdict

Ce n'était **pas le serveur** (CPU ≈ 3 % à 170 patients, pauses GC < 12 ms, historique servi en 13 ms) et
**pas le temps réel** (une mesure met 2 à 4 ms de l'appareil à la page, 16 à 23 ms au 95ᵉ centile).
C'était **la façon dont la page se remplissait** : ≈ 6 requêtes HTTP par patient, servies 6 par 6 par le
navigateur, chacune payant un aller-retour réseau. Plus la connexion est lente et plus il y a de patients,
plus c'est long : la connexion **amplifie** le problème, elle ne le crée pas.

| Mesure (170 patients) | Avant | Après |
| --- | --- | --- |
| Requêtes au chargement | ≈ 1 040 | ≈ 60 |
| Écran complet, 150 ms de latence (6 essais) | 0,9 à **17,9 s**, médiane ≈ 11 s | **0,76 à 0,87 s** |
| Écran complet, 40 ms | 1,1 à 2,4 s | 0,43 à 0,49 s |
| 95 % des patients identifiés, 150 ms | 1,3 à 2,4 s | 0,73 à 0,76 s |
| Ouverture du détail d'un patient, 150 ms | jamais en moins de 4 s (file pleine) | 0,43 s |
| Ouverture du détail, 0 ms | 190 à 370 ms | 110 à 140 ms |
| Tâches longues du navigateur (> 50 ms), 0 ms | 15, soit 1,9 s bloquée | 0 |

À 20 patients (configuration du VPS) le même défaut existait, en plus petit : 128 requêtes et un écran complet
en **2,1 à 5,4 s** à 150 ms de latence ; après correction, ≈ 30 requêtes et **0,71 à 0,73 s** (0,22 à 0,30 s
sans latence, 0,30 à 0,37 s à 40 ms).

## 2. Chaque élément, mesuré

| # | Élément | Mesure | Effet | Statut |
| --- | --- | --- | --- | --- |
| P-01 | **Une requête d'historique par carte et par paramètre** au chargement | 998 à 1 037 requêtes `/api/historique` à 170 patients ; attente moyenne dans la file du navigateur : 357 ms (0 ms), 2,2 s (40 ms) ; la dernière finit à 15,5 s | Courbes vides puis remplies au compte-gouttes ; les autres requêtes (dernières valeurs, détail) attendent derrière | **Corrigé** : `GET /api/recentes`, une réponse, en mémoire (`FenetreRecente`) |
| P-02 | **Chargement en cascade** : seuils → flux temps réel → séjours → dernières valeurs | 4 allers-retours avant d'identifier les patients ; `/api/dernieres` (tension, température) attendait 1,1 s (150 ms) à 2,6 s (40 ms, 170 patients) | Patients « non identifiés » et PA/T° à « — » pendant 1 à 3 s | **Corrigé** : tout part en parallèle à l'ouverture de la page |
| P-03 | **Fichiers et JSON non compressés, sans empreinte** | `app.js` 74 Ko (21 Ko en gzip) retéléchargé à chaque visite ; 200 patients d'historique = 5 Mo en ancien format | Coût sur une liaison lente (4G, Wi-Fi d'hôpital) | **Corrigé** : gzip au-delà de 1 400 octets, `ETag` + 304 |
| P-04 | **Tri de toutes les chambres à chaque nouvelle carte** (`localeCompare` avec options) | 330 ms de calcul au chargement de 170 patients (profil CPU), O(n² log n) | Page figée par à-coups au démarrage | **Corrigé** : un comparateur `Intl.Collator` créé une fois, un seul parcours |
| P-05 | **Détail d'un patient chargé paramètre après paramètre** | 6 allers-retours enchaînés (12 pour 30 min et plus) | 1 à 2 s à 150 ms de latence | **Corrigé** : requêtes en parallèle |
| P-06 | **Nagle** (petits paquets retenus jusqu'à 40 ms) hors `PosteSurveillance` | 1 200 petites requêtes : 10,8 s avec, 0,5 s sans (`PerformanceChargementTest`) | Le poste réglait déjà `web.tcpNoDelay`, mais pas les tests ni un autre programme | **Corrigé** : désactivé par défaut dans `ServeurWeb` |
| P-07 | Bandeau des alertes en cours | 69 alertes à 170 patients occupent tout le premier écran | Il faut faire défiler pour voir les patients | **Non corrigé** (choix d'affichage, lié au taux d'alertes gardé) : proposer de limiter sa hauteur |
| P-08 | Cartes hors de l'écran | Chiffres mis à jour seulement quand la carte devient visible | Voulu : le coût suit l'écran, pas le nombre de patients | Bon comportement, gardé |
| P-09 | Serveur (réception, alertes, base) | JFR 135 s à 170 patients : CPU 3 % en moyenne, 9,8 % au pire, 9 GC < 12 ms ; historique 10 min : 13 ms médian, 21 ms au pire | Aucun | Pas en cause |
| P-10 | Flux temps réel (SSE) | Appareil → page : 2 à 4 ms médian, ≤ 23 ms au 95ᵉ centile ; diffusion 2,4 µs par mesure vers 5 écrans | Aucun en local | Pas en cause localement. Cloudflare Tunnel envoie chaque morceau sans le retenir pour un flux sans `Content-Length` ([`shouldFlush` de cloudflared](https://github.com/cloudflare/cloudflared/blob/master/connection/connection.go)) |
| P-11 | VPS (CPU, mémoire, échange disque) et trajet Cloudflare | Non mesurable depuis le conteneur de développement | ? | **À mesurer** : workflow « Profilage du VPS » (section 4) |

## 3. Tests et outils

| Outil | Ce qu'il mesure | Lancer |
| --- | --- | --- |
| `PerformanceChargementTest` (JUnit, 5 tests) | Ancien chargement (1 200 requêtes, 5 connexions) contre une requête ; taille de la réponse (brut, gzip, ancien format) ; 304 des fichiers ; `FenetreRecente` à 1 000 patients ; diffusion SSE vers 5 écrans. Budgets larges : échoue sur un changement d'ordre de grandeur. Résultats ajoutés à `target/performances/resultats.csv` | `mvn test -Dtest='Performance*'` |
| `FenetreRecenteTest` (JUnit, 7 tests) | Format compact, fenêtre glissante, mesure en retard, patients sortis, borne mémoire | `mvn test -Dtest=FenetreRecenteTest` |
| `e2e/profilage-chargement.js` | Chromium réel : jalons (flux ouvert, 1re carte, 95 % identifiés, écran complet), chaque requête (file d'attente, temps serveur), tâches longues, fraîcheur du temps réel, ouverture du détail ; latence simulée | `node e2e/profilage-chargement.js target/profilage 0,40,150 3` (application lancée) |
| `e2e/analyser-profil-cpu.js` | Profil CPU de la page (avec `PROFIL_CPU=1`) : fonctions et lignes de `app.js` les plus coûteuses | `node e2e/analyser-profil-cpu.js target/profilage/chargement-0ms.cpuprofile` |
| JFR (Java Flight Recorder) | CPU, GC, attentes du serveur pendant le banc | `jcmd <pid> JFR.start settings=profile filename=app.jfr` puis `jfr summary app.jfr` |
| Workflow « Profilage du VPS » | Le vrai déploiement : voir section 4 | Actions > Profilage du VPS > Run workflow |

Chiffres mesurés par `PerformanceChargementTest` sur le conteneur de développement :

| Test | Résultat |
| --- | --- |
| Courbes de 200 patients, 1 200 requêtes (ancien) / 1 requête, latence 0 | 528 ms / 12 ms |
| Même chose, 40 ms par aller-retour | 10 001 ms / 47 ms |
| Taille pour 200 patients : ancien format / compact / compact gzip | 5,07 Mo / 344 Ko / 12 Ko |
| `FenetreRecente` : ajout d'une mesure ; JSON de 1 000 patients (70 s) | 164 ns ; 27 ms, 1,4 Mo brut |
| Diffusion SSE vers 5 écrans | 2,4 µs par mesure |
| `app.js` en gzip | 21 Ko (74 Ko brut) |

## 4. Le vrai VPS

Le conteneur de développement ne peut pas joindre le VPS. Le workflow `.github/workflows/profilage-vps.yml`
fait le travail depuis GitHub, sans rien modifier :

1. **Sur le VPS** : cœurs, modèle de processeur, mémoire et échange disque, CPU volé par l'hyperviseur
   (`vmstat`, colonne `st`), consommation de chaque conteneur, `/api/sante`, avertissements du journal,
   puis temps de réponse de chaque route **sur la machine elle-même** (sans Internet ni Cloudflare).
2. **Depuis Internet** : DNS, TCP, TLS et premier octet jusqu'au domaine, en-têtes Cloudflare (compression),
   puis le même banc Chromium que ci-dessus sur le site public, avec le compte `infirmier`.

Lecture : si les temps « sur la machine » sont bons et ceux « depuis Internet » mauvais, c'est le réseau
(Cloudflare, distance) ; si les deux sont mauvais, c'est le VPS (regarder `st`, la mémoire, l'échange disque).

## 5. Reproduire

```bash
D=.claude/skills/run-medical-monitoring/driver.mjs
node $D up 200 && sleep 75                       # 1re minute de courbes
PROFIL_CPU=1 node e2e/profilage-chargement.js target/profilage/apres 0,40,150 3
node e2e/analyser-profil-cpu.js target/profilage/apres/chargement-0ms.cpuprofile
mvn test -Dtest='Performance*'
```

Pour mesurer « avant » : construire `main` dans un autre dossier (`git worktree add /tmp/main origin/main`),
lancer son jar à la place du poste (`java -cp "/tmp/main/target/medical-monitoring.jar:/tmp/main/target/lib/*"
com.medmon.app.Application`) avec le même simulateur, et relancer le banc.
