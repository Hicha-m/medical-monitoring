# 0038. Serveur web et page découpés en un fichier par sujet

- Statut : acceptée (demande de hicham, 2026-12-24 : « plus facile à relire et à expliquer »)
- Date : 2026-12-25
- Exigences concernées : aucune nouvelle (lisibilité du code)

## Contexte
`ServeurWeb.java` (1 314 lignes) et `app.js` (2 189 lignes) contenaient tout : sécurité, routes, courbes, alertes, seuils. Pour
répondre à une question précise, il fallait chercher dans un seul long fichier.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Garder deux gros fichiers | rien à risquer | difficile à relire et à présenter |
| Framework (Spring, React) | découpage imposé | contraire à la consigne (ADR 0001, ADR 0008) |
| Plusieurs scripts classiques et variables globales | aucune nouveauté | l'ordre de chargement compte, chaque fichier peut modifier l'état des autres |
| Outil de construction (Vite, esbuild) | un seul fichier servi | une dépendance et une étape de plus |
| **Classes de routes en Java, modules JavaScript natifs** | chaque fichier dit ce qu'il utilise (`import`) ; rien à installer | plus de fichiers à charger à la première visite |

## Décision
- Java : `ServeurWeb` assemble ; `Acces` contrôle session et droits ; une classe `Routes…` par sujet ; `SourcesWeb` porte ce
  qu'elles lisent ; `Http` répond. Schéma dans [architecture.md](../architecture.md).
- Page : `app.js` démarre ; un module par sujet dans `web/tableau/`. L'état partagé est dans `etat.js`.
- **Aucun changement de comportement** : le code a été déplacé, pas réécrit. Les 31 routes gardent les mêmes droits.

## Conséquences
- La première visite demande 20 fichiers de plus. `index.html` les annonce (`modulepreload`) pour qu'ils arrivent ensemble ;
  ensuite, le navigateur garde sa copie et le poste répond 304 à chaque fichier. **En accès direct au port 8443** (HTTP/1.1,
  6 requêtes à la fois), l'ouverture de la page est plus lente ; derrière Cloudflare ou Caddy (HTTP/2), non : voir les mesures.
- Une faute dans un `import` empêcherait la page de démarrer : `scripts/verifier-modules.mjs` contrôle chaque import sur chaque
  pull request.
- Des modules s'importent l'un l'autre (rendu et cartes, par exemple). C'est permis tant qu'ils ne s'appellent pas pendant le
  chargement.

## Mesures
- 374 tests réussis ; parcours à l'écran : 25 étapes sur 25, aucune erreur JavaScript.
- Ouverture de la page jusqu'à l'écran complet (`e2e/profilage-chargement.js`, 19 patients, cache vide, médiane de 3 essais) :

| Latence simulée | Accès direct, avant | Accès direct, après | HTTP/2, avant | HTTP/2, après |
| --- | --- | --- | --- | --- |
| 0 ms | 214 ms | 293 ms | 224 ms | 230 ms |
| 40 ms | 320 ms | 498 ms | 308 ms | 310 ms |
| 150 ms | 750 ms | 1 386 ms | 745 ms | 715 ms |

- HTTP/2 mesuré avec un petit relais local devant le poste, pas sur le VPS.
- Temps réel inchangé : une mesure arrive dans la page en 1 à 3 ms (médiane), avant comme après.
- Choix : ce coût ne concerne que l'ouverture de la page en accès direct, et la page reste ouverte toute la journée. Si le poste
  devait être utilisé en direct à distance, mettre Caddy devant (profil `domaine`).
