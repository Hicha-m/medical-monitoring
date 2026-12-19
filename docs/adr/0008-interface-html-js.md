# 0008. Interface HTML, CSS et JavaScript vanilla

- Statut : acceptée (imposée par le professeur)
- Date : 2026-12-13
- Exigences : F3, F9

## Contexte
L'interface doit être moderne et réactive, sans framework.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Swing / JavaFX | tout en Java | rendu daté, écarté par l'équipe et le professeur |
| React, Vue | composants | framework, étape de build, hors consigne |
| HTML + CSS + JS vanilla servis par le programme | aucun outil, `EventSource` et `canvas` natifs | à structurer soi-même |

## Décision
Une page statique (`src/main/resources/web/`), courbes dessinées dans un `canvas`, données reçues par SSE.
CSP stricte : aucun script ni style en ligne.

## Conséquences
- Rien à installer côté navigateur. À 1000 patients, l'affichage doit se limiter aux cartes visibles.

## Mesures
Voir le [tableau de décision](../decisions.md), D-15.
