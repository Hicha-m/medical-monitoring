# 0011. Appareils 100 % simulés

- Statut : acceptée (imposée par la consigne)
- Date : 2026-12-13
- Exigences : F10

## Contexte
Aucun matériel réel. La consigne demande des programmes clients qui simulent les appareils.

## Décision
Le simulateur lance un thread virtuel par appareil. Chacun a son certificat, se connecte en TLS mutuel, envoie une
mesure par période et se reconnecte seul. La FC suit une marche aléatoire réaliste autour d'une valeur de repos,
avec des épisodes de tachycardie et de bradycardie (`simulateur.probabiliteAnomalie`).

## Conséquences
- Le même simulateur sert à la démonstration et aux bancs de charge (1000 appareils).
- Chaque nouveau paramètre vital demande son générateur (tension, SpO2, température).
