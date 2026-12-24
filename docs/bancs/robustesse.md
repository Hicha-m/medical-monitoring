# Scénario : base de données arrêtée pendant 30 s

Date : 2026-12-18. Programme `Application` par défaut (PostgreSQL, écriture par lots),
1000 appareils simulés à 1 mesure/s. PostgreSQL arrêté (`pg_ctlcluster 16 main stop`) puis redémarré 30 s plus tard.
Relevés sur `/api/sante` :

| Moment | Reçues | Écrites | En attente | Abandonnées | Échecs d'écriture | Appareils connectés |
| --- | --- | --- | --- | --- | --- | --- |
| Avant la panne | 13 186 | 13 159 | 0 | 0 | 0 | 1000 |
| Après 30 s de panne | 43 404 | 13 159 | 30 050 | 0 | 11 | 1000 |
| 15 s après le redémarrage | 60 622 | 60 502 | 0 | 0 | 11 | 1000 |
| Fin (simulateur arrêté) | 60 754 | 60 754 | 0 | 0 | 11 | 0 |

`SELECT count(*) FROM mesure` → 60 754. **Aucune mesure perdue.** Le tableau de bord a continué de recevoir
toutes les mesures pendant la panne, et les 11 lots en échec ont été réessayés (attente croissante, au plus 5 s).
Le pool a remplacé seul les connexions cassées.

Limite observée ce jour-là : les alertes ouvertes pendant la panne étaient affichées mais pas enregistrées en base.
**Corrigé depuis** ([ADR 0012](../adr/0012-durcissement.md)) : elles sont gardées en mémoire et réécrites dès que la base répond
(voir [decisions.md](../decisions.md), §5).
