# Supervision du poste

`GET /api/sante` est public et ne contient aucune donnée de patient. Il répond en deux temps : un verdict, puis les compteurs.

```json
{"statut":"DEGRADE","problemes":["SAUVEGARDE_ANCIENNE"],"derniereSauvegardeHeures":31, ...}
```

| Statut | HTTP | Sens |
| --- | --- | --- |
| `OK` | 200 | tout fonctionne |
| `DEGRADE` | 200 | le poste surveille les patients, mais quelqu'un doit intervenir |
| `PANNE` | 503 | la base ne répond plus : affichage et alertes continuent, rien n'est enregistré |
| pas de réponse | | poste éteint ou réseau coupé |

## Que faire

| Problème | Cause probable | Action |
| --- | --- | --- |
| `BASE_INJOIGNABLE` | PostgreSQL arrêté, disque plein | `docker compose ps`, `df -h`, `docker compose logs postgres` |
| `ALERTES_NON_ENREGISTREES` | base lente ou en panne | elles sont en mémoire et réécrites seules ; ne pas redémarrer le poste avant |
| `ECRITURE_EN_RETARD` | base trop lente | même vérification ; les mesures en attente sont perdues au-delà de la file |
| `AUCUN_APPAREIL` | réseau du service, simulateur arrêté | vérifier le port 9443 |
| `CERTIFICAT_EXPIRE_BIENTOT` | moins de 30 jours | refaire le certificat du poste (docs/deploiement.md) |
| `SAUVEGARDE_ABSENTE`, `SAUVEGARDE_ANCIENNE`, `SAUVEGARDE_EN_ECHEC` | mot de passe absent, disque plein | `docker compose logs sauvegarde` |

## Qui interroge

- **Une autre machine, toutes les 5 min** : `scripts/superviser-ticket.sh`, lancé par un minuteur systemd (installation
  ci-dessous). C'est la surveillance principale. Coût : 288 petites requêtes par jour.
- **GitHub Actions** (`supervision.yml`), en secours si cette machine tombe. Prévu toutes les 30 min, mais GitHub retarde
  ou saute ces exécutions (2 en 15 h, mesuré le 23/12/2026) et les suspend après 60 jours sans activité sur le dépôt. Il
  faut l'adresse du poste dans la variable ou le secret `MEDMON_DOMAINE`.

  Les deux partagent le même ticket : ouvert quand un problème dure plus d'une minute, fermé au retour à la normale.
- **Un service de surveillance** (UptimeRobot, Better Stack...) pour un contrôle chaque minute : surveiller l'adresse
  `/api/sante`, alerter si le code n'est pas 200 ou si la réponse contient `DEGRADE`.

## Installer la surveillance sur une autre machine

Il faut `gh` connecté (`gh auth status`) et systemd. Depuis un clone du dépôt :

```bash
mkdir -p ~/medmon-supervision ~/.config/systemd/user
cp scripts/superviser.sh scripts/superviser-ticket.sh ~/medmon-supervision/
cp deploiement/supervision/medmon-supervision.* ~/.config/systemd/user/
printf 'ADRESSE=https://adresse-du-poste\nGH_REPO=propriétaire/dépôt\n' > ~/medmon-supervision/reglages
systemctl --user daemon-reload && systemctl --user enable --now medmon-supervision.timer
sudo loginctl enable-linger "$USER"   # tourne aussi sans session ouverte
```

Journal : `journalctl --user -u medmon-supervision`. Arrêter : `systemctl --user disable --now medmon-supervision.timer`.
