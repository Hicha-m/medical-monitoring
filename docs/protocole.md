# Protocole appareil → serveur

Transport : socket TCP chiffrée en TLS (`SSLSocket`), port `reception.port` (9443 par défaut).
Chaque appareil ouvre **une connexion persistante** et envoie une ligne UTF-8 par mesure, terminée par `\n`.

```
MESURE|v1|<appareilId>|<patientId>|<chambre>|<TYPE>|<valeur>|<horodatageEpochMillis>
```

| Champ | Exemple | Règle |
| --- | --- | --- |
| entête | `MESURE` | fixe |
| version | `v1` | permet de faire évoluer le format |
| appareilId | `APP-101` | non vide, sans `\|` |
| patientId | `PAT-001` | non vide, sans `\|` |
| chambre | `101` | non vide, sans `\|` |
| TYPE | `FREQUENCE_CARDIAQUE` | une constante de `TypeParametre` : FREQUENCE_CARDIAQUE, SATURATION_OXYGENE, PRESSION_SYSTOLIQUE, PRESSION_DIASTOLIQUE, FREQUENCE_RESPIRATOIRE, TEMPERATURE. Valeur refusée hors de la plage plausible du type (ADR 0012) |
| valeur | `72.00` | décimal, point comme séparateur |
| horodatage | `1766080000000` | millisecondes depuis 1970 (UTC), heure de l'appareil |

Le serveur ne répond pas. Une ligne invalide est journalisée et ignorée, la connexion reste ouverte.
Encodage et décodage : `com.medmon.protocole.CodecMessage`.

## Pourquoi ce format plutôt que JSON ou HTTP

- Une ligne texte se lit avec un `BufferedReader` : aucun parseur ni dépendance.
- Plus compact que JSON pour un message envoyé chaque seconde par chaque appareil.
- La version dans chaque ligne permet d'ajouter des champs sans casser les anciens appareils.
- Une connexion persistante évite de refaire la négociation TLS à chaque mesure, contrairement à une requête HTTP par mesure.
