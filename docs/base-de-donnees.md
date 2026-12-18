# Base de données

Deux tables suffisent aujourd'hui : les **mesures** (l'historique, écrit en masse) et les **alertes**
(peu nombreuses, lues au démarrage pour reprendre les alertes en cours). Le même schéma existe pour PostgreSQL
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
    }
```

| Index | Requête servie |
| --- | --- |
| `mesure (patient_id, type, horodatage)` | historique d'un patient pour un paramètre sur une période |
| `alerte (debut) WHERE fin IS NULL` (partiel) | alertes actives au démarrage et sur `/api/alertes/actives` |

Les identifiants patient et appareil sont du texte sans clé étrangère : le MVP n'a pas encore de table patient.
C'est volontaire pour commencer, et c'est la première évolution prévue.

## Volumétrie

| Hypothèse | Valeur |
| --- | --- |
| Patients | 1000 |
| Mesures par patient et par seconde | 1 (FC, SpO2) à 1/900 (température) |
| Lignes par jour, FC seule | 86,4 millions |
| Taille d'une ligne (PostgreSQL, avec index) | environ 100 octets, soit ~8,6 Go par jour |

À ce volume, une insertion par mesure ne tient pas : les mesures sont écrites **par paquets** (voir decisions.md).
Il faudra aussi une durée de conservation et, pour PostgreSQL, un partitionnement par jour.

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
