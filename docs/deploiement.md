# Déployer sur un serveur (VPS) avec Docker

Ce guide met en ligne le poste de surveillance complet : le programme Java, PostgreSQL, et en option les
appareils simulés et un HTTPS public avec un vrai certificat. Tout tourne avec `docker compose`.

> Données **fictives uniquement**. Un VPS ordinaire n'est pas un hébergeur certifié de données de santé (HDS).

## 1. Ce qu'il faut

| Élément | Minimum conseillé |
| --- | --- |
| VPS | Ubuntu 24.04, 2 vCPU, 4 Go de RAM |
| Disque | 20 Go pour une démo à 20–100 patients ; à 1000 patients, compter `conservation.limiteTotale` (2 Go par défaut, 20 Go conseillés, ADR 0016), plus les alertes et bilans gardés à vie et les 14 sauvegardes |
| Nom de domaine | Facultatif ; nécessaire pour un certificat Let's Encrypt (sinon : alerte du navigateur) |
| Ports ouverts | 22 (SSH), 8443 (tableau de bord) ou 80 + 443 (avec un domaine), 9443 seulement si des appareils extérieurs envoient des mesures |

## 2. Préparer le VPS (une fois)

```bash
# Docker (script officiel)
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker $USER && newgrp docker

# Pare-feu
sudo ufw allow 22/tcp
sudo ufw allow 8443/tcp          # ou : sudo ufw allow 80,443/tcp  avec un domaine
sudo ufw enable
```

**Attention : Docker contourne `ufw`** pour les ports qu'il publie. Ce qui protège vraiment, c'est la liste
`ports:` de `docker-compose.yml` : la base n'y figure pas (jamais joignable depuis Internet). Pour ne pas
publier le port des appareils (9443), mettre `MEDMON_ADRESSE_RECEPTION=127.0.0.1` dans `.env`.

## 3. Installer

```bash
git clone https://github.com/Hicha-m/medical-monitoring.git && cd medical-monitoring
cp deploiement/env.exemple .env
nano .env     # remplir les mots de passe (openssl rand -base64 24) et MEDMON_NOM_PUBLIC
```

| Clé de `.env` | Rôle |
| --- | --- |
| `MEDMON_TLS_MOTDEPASSE` | Protège les fichiers de certificats |
| `MEDMON_DB_MOTDEPASSE` | Mot de passe de PostgreSQL |
| `MEDMON_SAUVEGARDE_MOTDEPASSE` | Chiffre les sauvegardes. **À garder aussi ailleurs que sur le serveur** |
| `MEDMON_NOM_PUBLIC` | Domaine (ex. `medmon.mondomaine.fr`) ou IP du VPS ; mis dans le certificat du poste |
| `MEDMON_COMPTE_INITIAL`, `..._MOTDEPASSE` | Premier compte soignant, créé au premier démarrage (10 caractères minimum) |
| `MEDMON_SIMULATEUR_NOMBREAPPAREILS` | Nombre d'appareils simulés (un certificat chacun) |
| `MEDMON_CONSERVATION_*` | Âge maximal du détail (24 h ici) et des résumés par minute (30 jours ici), en plus des budgets de place ; 0 = sans limite d'âge, le réglage par défaut du programme (détail gardé pendant le séjour et 48 h après, ADR 0018) |

## 4. Démarrer

```bash
docker compose up -d --build                        # poste + base (compile l'image : 2–3 min la 1re fois)
docker compose --profile simulateur up -d           # + appareils simulés, pour une démonstration
docker compose ps                                    # « healthy » = prêt
docker compose logs -f poste                         # journaux
```

Au premier démarrage, le service `certificats` crée une autorité propre à ce déploiement, le certificat du
poste et un certificat par appareil simulé, puis s'arrête. La clé de l'autorité reste dans son propre volume
(`autorite`), monté seulement dans ce service. Le poste démarre en **mode production** : il refuse les
mots de passe par défaut, exige le TLS mutuel des appareils et la connexion des soignants.

Ouvrir `https://<IP ou domaine>:8443/`. Sans domaine, le navigateur affiche une alerte : le certificat est
signé par l'autorité du déploiement, que le navigateur ne connaît pas. Pour la faire disparaître sur un poste
de démonstration, importer l'autorité :
`docker compose cp poste:/certs/autorite.crt .` puis l'ajouter aux autorités de confiance du système.

Après le premier démarrage, vider les deux lignes `MEDMON_COMPTE_INITIAL*` de `.env`. Autres comptes : se
connecter avec `admin` (mot de passe affiché une fois : `docker compose logs poste | grep -A2 "Compte administrateur"`),
ou en ligne de commande :

```bash
docker compose run --rm --no-deps poste compte nawfal medecin   # infirmier, medecin ou admin ; pris en compte sans redémarrer
```

## 5. HTTPS public avec un nom de domaine (conseillé)

1. Faire pointer le domaine (enregistrement DNS A) vers l'IP du VPS ; ouvrir 80 et 443.
2. Dans `.env` : `MEDMON_NOM_PUBLIC=medmon.mondomaine.fr` et `MEDMON_ADRESSE_WEB=127.0.0.1`.
3. `docker compose --profile domaine up -d`

Caddy obtient et renouvelle seul un certificat Let's Encrypt, et transmet au poste **en HTTPS** (il vérifie
le certificat du poste avec l'autorité du déploiement) : le chiffrement reste de bout en bout. Le flux temps
réel (SSE) passe sans tampon. Le poste ne croit l'adresse client transmise (`X-Forwarded-For`) que de la part
de Caddy (`web.proxysDeConfiance`), pour que le blocage après échecs de connexion vise le bon client.

## 6. Exploitation

| Tâche | Commande |
| --- | --- |
| État de fonctionnement | `curl -k https://localhost:8443/api/sante` (compteurs, conservation, écritures) |
| Mettre à jour | `docker compose exec sauvegarde /sauvegarde.sh sauver`, puis `git pull && docker compose up -d --build`. Le schéma de la base se met à jour seul au démarrage ; un programme plus ancien que la base refuse de démarrer, revenir en arrière demande donc cette sauvegarde |
| Sauvegardes | automatiques, chaque jour à 3 h UTC ; `docker compose exec sauvegarde /sauvegarde.sh liste` (ou `sauver`, `verifier`) |
| Révoquer un appareil perdu | page d'administration (compte `admin`), sans redémarrage |
| Taille de la base | `docker compose exec postgres psql -U medmon -c "select pg_size_pretty(pg_database_size('medmon'))"` |
| Tout arrêter (données gardées) | `docker compose --profile simulateur --profile domaine down` |

### Sauvegardes et restauration (ADR 0022)

Chaque sauvegarde est chiffrée, puis restaurée dans une base temporaire et comparée table par table. Elle contient la
base, les comptes, la clé des identités et les certificats du poste. **Elle reste sur le serveur tant qu'on ne la copie
pas ailleurs.** Depuis une autre machine, par exemple chaque nuit avec `cron` :

```bash
ssh <utilisateur>@<vps> 'cd medical-monitoring && docker compose exec -T sauvegarde tar -C /sauvegardes -c .' | tar -x -C ~/sauvegardes-medmon
```

Restaurer (la base en place est renommée, pas supprimée) :

```bash
docker compose stop poste simulateur
docker compose exec sauvegarde /sauvegarde.sh restaurer medmon-AAAAMMJJTHHMMSSZ
# Seulement si les comptes ou la clé des identités sont perdus aussi :
docker compose run --rm --no-deps -v medical-monitoring_comptes:/destination sauvegarde annexes medmon-AAAAMMJJTHHMMSSZ donnees /destination
docker compose up -d
```

La clé de l'autorité (volume `autorite`) n'est pas dans les sauvegardes, pour rester à un seul endroit : la copier une
fois à la main. Sans elle, il faut refaire les certificats des appareils.

En développement : `docker compose -f docker-compose.dev.yml run --rm sauvegarde sauver` (dossier `sauvegardes/`).

## 7. Ce qui a été vérifié (2026-12-18)

Image construite et lancée avec `docker compose` dans un conteneur de test : poste en mode production,
PostgreSQL, 20 appareils simulés en TLS mutuel (certificats créés en 0,5 s par openssl), connexion d'un
soignant et tableau de bord en direct, en accès direct (8443) puis derrière Caddy (avec un certificat local
pour `localhost`, Let's Encrypt n'étant pas joignable sans domaine public). Redémarrage de PostgreSQL : écriture
reprise en moins de 10 s, aucune mesure perdue. Arrêt complet puis redémarrage : certificats, comptes et
résumés par minute conservés. Non vérifié ici : l'étape Maven de l'image (le réseau du conteneur de test
bloque Maven Central ; sur un VPS normal elle télécharge les dépendances) et Let's Encrypt avec un vrai domaine.

## 8. Déployer depuis GitHub (sans se connecter au VPS)

Le workflow `.github/workflows/deployer-vps.yml` fait les étapes 2 à 4 tout seul : il installe Docker si besoin,
copie le code de `main` sur le VPS (`~/medical-monitoring`, le `.env` et les volumes restent en place), crée le
`.env` au premier passage avec des mots de passe tirés sur le VPS, lance `docker compose up -d --build` puis attend
que `/api/sante` réponde.

1. Dans GitHub : Settings > Secrets and variables > Actions, créer `VPS_HOTE`, `VPS_UTILISATEUR`, `VPS_CLE_SSH`
   (clé privée dont la clé publique est dans `~/.ssh/authorized_keys` du VPS) et `MEDMON_COMPTE_MOTDEPASSE`.
2. Onglet Actions > « Déployer sur le VPS » > Run workflow (case « simulateur » cochée pour la démonstration).
3. Ouvrir `https://<VPS_HOTE>:8443/` et se connecter avec `infirmier` et ce mot de passe.

## 9. HTTPS public par Cloudflare Tunnel (conseillé sur Oracle Cloud)

Avec un tunnel, le VPS n'ouvre **aucun port** : le connecteur `cloudflared` sort vers Cloudflare, qui sert le
domaine en HTTPS avec un vrai certificat. Plus besoin de toucher aux règles réseau de l'hébergeur (sur Oracle
Cloud : « security list » du VCN et iptables de l'image).

1. Cloudflare Zero Trust > Networks > Tunnels > Create a tunnel > Cloudflared, nom `medmon`. Copier le jeton
   (la longue valeur après `--token`) dans le secret GitHub `TUNNEL_TOKEN`.
2. Onglet « Public Hostname » du tunnel : sous-domaine `medmon`, votre domaine, service **HTTPS** `127.0.0.1:8443`,
   puis Additional application settings > TLS > **No TLS Verify** activé (le poste a un certificat de
   l'autorité du déploiement, inconnue de Cloudflare ; entre le connecteur et le poste, le trafic reste chiffré et ne quitte pas la machine).
3. Secret GitHub `MEDMON_DOMAINE` = `medmon.votredomaine.fr`, puis lancer « Déployer sur le VPS » (case
   « tunnel » cochée). Le workflow ajoute le jeton au `.env`, ne publie plus 8443 et 9443 que sur
   `127.0.0.1`, démarre le service `tunnel` et vérifie `https://<domaine>/api/sante`.

Le connecteur tourne sur le réseau de l'hôte ; le poste ne croit `X-Forwarded-For` que de la part de la passerelle Docker (172.28.0.1, port lié à 127.0.0.1), pour que le
blocage après échecs de connexion vise le vrai visiteur.

## 10. Régie de la simulation sur le VPS

La régie (panneau admin du simulateur, port 8444) n'est publiée que sur `127.0.0.1` du VPS. Depuis son PC :

```bash
ssh -L 8444:127.0.0.1:8444 <utilisateur>@<vps>       # laisser ouvert
```

puis ouvrir `https://localhost:8444/` (alerte de certificat normale). Identifiant `admin` ; mot de passe affiché
une seule fois au premier lancement, à relire sur le VPS :
`cd ~/medical-monitoring && docker compose logs simulateur | grep -A2 "Compte administrateur"`.
Le compte est gardé dans le volume `regie`. Changer le mot de passe :
`docker compose exec simulateur java -cp "/app/medical-monitoring.jar:/app/lib/*" com.medmon.securite.OutilCompte admin /app/donnees/admins.properties`.

### Exposer la régie sur un nom public (facultatif)

Dans le tunnel Cloudflare, ajouter un Public Hostname : service **HTTPS** `localhost:8444`, **No TLS Verify**.
Le nom doit être à **un seul niveau** sous le domaine Cloudflare (`admin-medical.hicham.dpdns.org`, pas
`admin.medical.hicham.dpdns.org`) : le certificat gratuit de Cloudflare ne couvre que `*.hicham.dpdns.org`, un
nom à deux niveaux échoue avec « handshake failure ». Protéger ce nom par Cloudflare Access (fiche de menaces R5, R6).

## 11. Données au repos et hébergement HDS

Les identités sont toujours chiffrées en base. Pour chiffrer aussi le disque (base, clés, certificats, sauvegardes) :

```bash
sudo apt install cryptsetup-bin
sudo scripts/chiffrer-disque.sh creer 20G      # demande un mot de passe : le garder, personne ne peut le retrouver
sudo scripts/chiffrer-disque.sh migrer         # copie les données et bascule ; les anciens volumes restent en place
```

**Après chaque redémarrage du serveur**, il faut `sudo scripts/chiffrer-disque.sh ouvrir` : sans le mot de passe, les
conteneurs refusent de démarrer. Faire une sauvegarde avant la migration.

Cela ne remplace pas un hébergeur certifié. En France, héberger pour un tiers des données de santé recueillies pendant
des soins exige la certification **HDS** (article L.1111-8 du code de la santé publique ; [référentiel HDS v2](https://esante.gouv.fr/produits-services/hds), seul
valable depuis le 16 mai 2026). Un hôpital qui héberge ses propres données n'y est pas soumis. Un VPS ordinaire ne convient que
parce que tous nos patients sont inventés. Pour de vrais patients :

| Sujet | Ici | Avec de vrais patients |
| --- | --- | --- |
| Hébergement | VPS ordinaire ou poste local | hébergeur certifié HDS, ou serveur de l'hôpital |
| Clé de chiffrement | fichier sur la machine | coffre de clés (KMS ou HSM) séparé |
| Passage par Cloudflare | oui, Cloudflare voit le trafic en clair | non : accès par le réseau de l'hôpital ou un VPN |
| Analyse d'impact (AIPD) | non faite | obligatoire en pratique, avec le délégué à la protection des données |

## 12. Réseaux et configuration de référence

Deux réseaux ([ADR 0029](adr/0029-reseaux-docker.md)) : `donnees` (base, poste, sauvegarde ; sans sortie vers Internet) et `interne`
(poste, simulateur, Caddy). Matrice relevée le 2026-12-23 par `scripts/verifier-reseau.sh`, qui essaie chaque accès depuis le conteneur
concerné, par adresse IP, pendant que la base répond au poste :

| Depuis | Destination | Attendu | Avant | Après |
| --- | --- | --- | --- | --- |
| Hôte | Poste, tableau de bord (8443) | autorisé | autorisé | autorisé |
| Hôte | Poste, réception (9443) | autorisé | autorisé | autorisé |
| Hôte | Base (5432), port publié | refusé | refusé | refusé |
| Poste | Base | autorisé | autorisé | autorisé |
| Sauvegarde | Base | autorisé | autorisé | autorisé |
| Simulateur | Poste, réception (9443) | autorisé | autorisé | autorisé |
| Simulateur | Base | refusé | **autorisé** | refusé |
| Caddy (proxy) | Poste, tableau de bord (8443) | autorisé | autorisé | autorisé |
| Caddy (proxy) | Base | refusé | **autorisé** | refusé |
| Base | Internet | refusé | **autorisé** | refusé |

L'administrateur de la machine hôte peut toujours joindre un conteneur par son adresse : « refusé » veut dire « aucun port publié ».

Configuration de référence des mesures : Docker 29.10.1, Compose 5.8.1, PostgreSQL 16.16, Caddy 2.11.9, Temurin 21.0.13.1, cloudflared
2026.12.2, 6 lits simulés. Démarrage complet jusqu'à « healthy » : 11,8 s.

| Au repos, 6 lits | CPU | Mémoire |
| --- | ---: | ---: |
| Poste | 1,3 % | 111 Mo |
| Simulateur | 0,9 % | 112 Mo |
| Base (72 Mo sur disque) | 0,2 % | 26 Mo |
| Sauvegarde | 0 % | 2 Mo |

`docker compose down` puis `up -d` : mêmes séjours retrouvés. **`docker compose down -v` efface la base, les comptes, les clés et les
sauvegardes** : seulement pour repartir de zéro.
