# Base de données

Quatre tables : les **mesures** brutes (écrites en masse, gardées 24 h), leur **résumé par minute** (gardé
30 jours, ADR 0014), les **alertes** (peu nombreuses, lues au démarrage pour reprendre les alertes en cours,
avec l'acquittement) et le **journal d'audit** (connexions, refus, acquittements). Le même schéma existe pour PostgreSQL
(`src/main/resources/sql/postgres/schema.sql`) et SQLite (`.../sqlite/schema.sql`) ; le choix se fait par `db.type`.

## Schéma actuel

```mermaid
erDiagram
    MESURE {
        bigint id PK
        text appareil_id "APP-101"
        text patient_id "PAT-001"
        text chambre "101"
        text type "FREQUENCE_CARDIAQUE"
        double valeur "72.0"
        timestamptz horodatage "heure de l'appareil"
    }
    ALERTE {
        bigint id PK
        text patient_id
        text chambre
        text type
        text niveau "BASSE, HAUTE, SIGNAL_PERDU"
        text gravite "AVERTISSEMENT, CRITIQUE"
        double valeur_declenchement
        timestamptz debut "début de l'épisode"
        timestamptz fin "null tant qu'active"
        text acquittee_par "soignant"
        timestamptz acquittee_a
    }
    MESURE_MINUTE {
        text patient_id PK
        text type PK
        timestamptz minute PK "début de la minute"
        text chambre
        double minimum
        double maximum
        double moyenne
        int nombre "mesures résumées"
    }
    JOURNAL_AUDIT {
        bigint id PK
        timestamptz horodatage
        text utilisateur
        text action "CONNEXION, ACQUITTEMENT..."
        text detail
        text adresse "IP"
    }
    MESURE ||..o| MESURE_MINUTE : "résumées chaque minute"
```

| Index | Requête servie |
| --- | --- |
| `mesure (patient_id, type, horodatage)` | historique d'un patient pour un paramètre sur une période |
| `mesure USING BRIN (horodatage)` | résumé et purge par date (40 Ko pour 8,4 M lignes, presque gratuit à l'insertion) |
| `mesure_minute (patient_id, type, minute)` (clé) | tendance d'un patient (`/api/tendance`), pas de résumé en double |
| `alerte (debut) WHERE fin IS NULL` (partiel) | alertes actives au démarrage et sur `/api/alertes/actives` |

Les identifiants patient et appareil sont du texte sans clé étrangère : le MVP n'a pas encore de table patient.
C'est volontaire pour commencer, et c'est la première évolution prévue.

## Volumétrie

| Hypothèse | Valeur |
| --- | --- |
| Patients | 1000 |
| Mesures par seconde (6 paramètres, fréquences propres) | ≈ 2 300 |
| Lignes brutes par jour | ≈ 200 millions |
| Taille d'une mesure (PostgreSQL, index compris, mesurée) | 212 octets, soit ≈ 42 Go par jour |
| Résumés par minute par jour | 8,6 millions × 184 octets ≈ 1,6 Go |
| Régime stable (24 h de brutes + 30 j de résumés) | ≈ 90 Go |

À ce volume, une insertion par mesure ne tient pas : les mesures sont écrites **par paquets** (D-04). La table
ne grossit plus sans fin grâce à la conservation (D-20, ADR 0014). Au-delà, partitionner par jour.

## Évolutions prévues

```mermaid
erDiagram
    PATIENT ||--o{ ADMISSION : "séjourne"
    APPAREIL ||--o{ ADMISSION : "affecté à"
    PATIENT ||--o{ MESURE : "a"
    PATIENT ||--o{ ALERTE : "déclenche"
    PATIENT ||--o{ SEUIL_PATIENT : "seuils propres"
    ALERTE ||--o{ ACQUITTEMENT : "acquittée par"
    SOIGNANT ||--o{ ACQUITTEMENT : "acquitte"

    PATIENT {
        text id PK
        text nom
        date naissance
    }
    APPAREIL {
        text id PK
        text certificat_cn
    }
    ADMISSION {
        bigint id PK
        text patient_id FK
        text appareil_id FK
        text chambre
        timestamptz debut
        timestamptz fin
    }
    SEUIL_PATIENT {
        text patient_id FK
        text type
        double min
        double max
    }
    ACQUITTEMENT {
        bigint id PK
        bigint alerte_id FK
        text soignant
        timestamptz instant
    }
    SOIGNANT {
        text identifiant PK
        text empreinte
    }
```

- **Admission** : c'est le serveur, et non l'appareil, qui sait quel patient est relié à quel appareil.
  Un appareil mal configuré ne peut plus attribuer ses mesures au mauvais patient.
- **Seuils par patient** : un enfant, un sportif ou un insuffisant cardiaque n'ont pas les mêmes plages.
- **Acquittement** : traçabilité de qui a pris en charge une alerte, et quand.
