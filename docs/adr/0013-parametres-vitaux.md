# 0013. Six paramètres vitaux, chacun à sa fréquence

- Statut : acceptée
- Date : 2026-12-18
- Exigences : consigne « plusieurs données (FC, tension, SpO2…) envoyées régulièrement » ; ne pas surcharger le
  serveur ni la base ; éviter la fatigue d'alarme (ADR 0006)

## Contexte
Le MVP ne surveillait que la fréquence cardiaque. La consigne cite la tension et la SpO2. Une infirmière relève
aussi la fréquence respiratoire et la température : ce sont, avec les trois premières, les constantes du score
NEWS2, utilisé dans les hôpitaux pour repérer un patient qui se dégrade.

## Options étudiées
| Question | Options | Choix |
| --- | --- | --- |
| Paramètres | FC seule ; FC + PA + SpO2 ; les 6 constantes NEWS2 | FC, SpO2, PA systolique, PA diastolique, FR, température |
| Tension | un paramètre « 120/80 » ; deux paramètres | deux paramètres : chacun a ses seuils, ses alertes et sa courbe ; envoyés au même instant par le même brassard |
| Qui envoie | un appareil par paramètre ; un moniteur multiparamètre par patient | un moniteur par patient (une connexion TLS, un certificat, comme au chevet) |
| Fréquence | tout à 1 Hz ; fréquence propre à chaque paramètre | FC et SpO2 1 s (continus), FR 4 s, PA 30 s, température 60 s (configurable) |
| Confirmation des alertes | même délai partout ; délai par paramètre | 10 s pour les paramètres continus ; **une seule mesure** pour la PA et la température (valeur déjà stabilisée, la suivante arrive 30 s ou 1 min plus tard) |
| Perte de signal | même délai partout ; selon la fréquence | 10 s (FC, SpO2), 15 s (FR), 95 s (PA), 185 s (température) : environ 3 mesures manquées pour les lents |

## Décision
Seuils dans `config.properties` (D-18), fréquences par paramètre (D-19), délais par paramètre
(`alertes.delaiConfirmationMs.<TYPE>`, `alertes.delaiPerteSignalMs.<TYPE>`). Le tableau de bord montre les paramètres
continus en courbe et les autres en cases chiffrées (« PA 120/78 ») ; `GET /api/dernieres` donne à l'ouverture la
dernière valeur de chaque paramètre depuis la mémoire du serveur, sans attendre la prochaine mesure de tension.

## Conséquences
- 1000 patients × 6 paramètres = 2 300 mesures/s, tenues avec une latence p99 de 2 ms et 7 % de CPU (§3 ter).
- La base grossit d'environ 39 Go par jour à 1000 patients (195 octets par mesure, index compris) : il faudra une
  durée de conservation ou une agrégation par minute des anciennes mesures (fait depuis : ADR 0014, 0016 et 0018 ; une mesure
  pèse maintenant 6,5 octets).
- Ajouter un paramètre : une constante dans `TypeParametre`, ses seuils, un profil de simulation.
