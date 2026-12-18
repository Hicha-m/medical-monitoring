# Fluidité de l'affichage : mesures (18/12/2026)

Problème constaté sur la vidéo du parcours : la courbe avance par sauts d'une seconde (une mesure par seconde).

## Ce qui a changé côté page

- **Rendu continu** : une boucle `requestAnimationFrame` (30 images/s au plus, en pause si l'onglet est caché) fait glisser la fenêtre de la courbe en continu. La tête de courbe est interpolée entre deux mesures, avec un retard d'un intervalle de mesure (estimé par appareil). Le chiffre, lui, s'affiche dès réception.
- **Les événements ne touchent plus le DOM** : une mesure met à jour l'état ; la boucle applique les changements aux seules cartes visibles (IntersectionObserver).
- **Coûts supprimés à grande échelle** : index des alertes actives par patient ; plus de `getBoundingClientRect` (ResizeObserver) ; formateurs de nombres réutilisés ; bandeau et indicateurs reconstruits 4 fois/s au plus ; état des cartes écrit seulement s'il change ; cartes hors écran ni mises en page ni peintes (`content-visibility: auto`).
- La page accepte aussi un événement `mesures` (tableau), si le serveur regroupe les mesures.

## Résultats (`node e2e/fluidite.js`)

Conteneur 4 cœurs partagé par le serveur, PostgreSQL, le simulateur et Chromium sans GPU : des chiffres pessimistes.
Serveur avec écriture en base par lots et mesures SSE regroupées toutes les 50 ms.

| Scénario | Mesures reçues/s | Images/s | Fil principal occupé | CPU serveur | Insertions/s |
|---|---|---|---|---|---|
| 6 appareils, 1 Hz | 6 | 30 | 11 % | 2 % | 6 |
| 6 appareils, 4 Hz | 24 | 30 | 18 % | 4 % | 24 |
| 200 appareils, 1 Hz | 200 | 30 | 26 % | 10 % | 200 |
| 200 appareils, 4 Hz | 800 | 30 | 31 % | 11 % | 790 |
| 1000 appareils, 1 Hz | 1004 | 28 | 48 % | 10 % | 998 |
| 1000 appareils, 4 Hz | 3992 | 27 | 70 % | 30 % | 4013 |

Avant ces changements, à 1000 appareils : fil principal saturé (92 % à 1 Hz, 120 % à 4 Hz), 1 à 8 images/s, et à 4 Hz la page ne recevait qu'environ 1 500 des 4 000 mesures/s.

Avec l'écriture en base mesure par mesure (sans lots), 200 appareils à 4 Hz saturent le pool de connexions (« aucune connexion disponible ») : le 4 Hz n'est tenable qu'avec l'écriture par lots.
