# 0009. Threads virtuels et verrous par patient

- Statut : acceptée
- Date : 2026-12-18
- Exigences : F1, N2 ; séance 11:53 (« comment gérer plusieurs appareils en même temps ? »)

## Contexte
Chaque appareil garde une connexion ouverte et bloque en lecture. À 1000 appareils, un thread système par connexion
coûte cher, et un pool de taille fixe fait attendre les appareils au-delà de sa taille.

## Options étudiées
| Option | Pour | Contre |
| --- | --- | --- |
| Un thread système par connexion | simple | ~1 Mo de pile chacun, ordonnancement lourd à 1000 |
| Pool fixe de threads | borné | un appareil attend qu'un thread se libère |
| NIO non bloquant (sélecteur) | très efficace | code complexe, TLS avec `SSLEngine` à la main |
| Threads virtuels (Java 21) | code bloquant simple, des milliers de connexions | `synchronized` bloque le thread porteur pendant une attente |

## Décision
Un thread virtuel par connexion (`reception.threads=virtuels`, comparable à `systeme`). Les alertes d'un même
(patient, paramètre) sont évaluées sous un `ReentrantLock` et non `synchronized`.

## Mesures
Voir le [tableau de décision](../decisions.md) (D-02, D-03) : avec `synchronized`, le débit s'effondrait à 1000 appareils.
