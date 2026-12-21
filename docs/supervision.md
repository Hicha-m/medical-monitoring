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

- **GitHub Actions** (`supervision.yml`), toutes les 30 min : ouvre un ticket, le ferme au retour à la normale. Il faut
  l'adresse du poste dans la variable ou le secret `MEDMON_DOMAINE`. GitHub peut retarder ces exécutions, et les
  suspend après 60 jours sans activité sur le dépôt.
- **N'importe quelle autre machine** : `scripts/superviser.sh https://adresse` (code 0, 1 ou 2), par exemple avec `cron`.
- **Un service de surveillance** (UptimeRobot, Better Stack...) pour un contrôle chaque minute : surveiller l'adresse
  `/api/sante`, alerter si le code n'est pas 200 ou si la réponse contient `DEGRADE`.
