# Base de données

Les **mesures** brutes (écrites en masse, format compact de 52 octets), leur **résumé par minute** et **par heure**
(ADR 0014, ADR 0016), les **patients** et leurs **séjours** (ADR 0017), les **alertes** (lues au démarrage pour
reprendre les alertes en cours, avec l'acquittement) et le **journal d'audit**. Le même schéma existe pour PostgreSQL
(`src/main/resources/sql/postgres/schema.sql`) et SQLite (`.../sqlite/schema.sql`) ; le choix se fait par `db.type`.
La place des mesures est bornée par des budgets réglables (`conservation.limiteBrutes=1Go`, `limiteTotale=2Go`).

## Schéma actuel

```mermaid
erDiagram
    PATIENT ||--o{ SEJOUR : "séjourne"
    SEJOUR ||..o{ MESURE : "patient_id + période"
    TYPE_PARAMETRE ||--o{ MESURE : "type"
    MESURE ||..o| MESURE_MINUTE : "résumées chaque minute"
    MESURE_MINUTE ||..o| MESURE_HEURE : "résumées chaque heure"
    PATIENT {
        text ipp PK "416196626"
        text nom
        text prenom
        text sexe
        date date_naissance
        text nir "sécurité sociale"
        text groupe_sanguin
        int taille_cm
        real poids_kg
        text telephone
        text adresse
        text allergies
        text antecedents
        text traitement
        text personne_prevenir
    }
    SEJOUR {
        text id PK
        text ipp FK
        text unite
        text chambre
        text lit
        text appareil_id
        text pathologie "BPCO, SEPSIS..."
        text motif
        timestamptz admission
        timestamptz sortie_prevue
        timestamptz sortie "null tant qu'en cours"
        text motif_sortie "RETOUR_DOMICILE, DECES..."
    }
    MESURE {
        timestamptz horodatage "heure de l'appareil"
        real valeur
        smallint type "code"
        text patient_id "IPP"
    }
    TYPE_PARAMETRE {
        smallint code PK
        text nom
        text unite
    }
    MESURE_MINUTE {
        timestamptz minute PK
        real minimum
        real maximum
        real moyenne
        smallint type PK
        smallint nombre
        text patient_id PK
    }
    MESURE_HEURE {
        timestamptz heure PK
        real minimum
        real maximum
        real moyenne
        smallint type PK
        int nombre
        text patient_id PK
    }
    ALERTE {
        bigint id PK
        text patient_id
        text chambre
        text type
        text niveau "BASSE, HAUTE, SIGNAL_PERDU"
        text gravite "AVERTISSEMENT, CRITIQUE"
        double valeur_declenchement
        timestamptz debut
        timestamptz fin "null tant qu'active"
        text acquittee_par
        timestamptz acquittee_a
    }
    JOURNAL_AUDIT {
        bigint id PK
        timestamptz horodatage
        text utilisateur
        text action "CONNEXION, ACQUITTEMENT, ADMISSION, SORTIE..."
        text detail
        text adresse "IP"
    }
```

| Index | Requête servie |
| --- | --- |
| `mesure USING BRIN (horodatage)` | historique ≤ 10 min, résumé et purge par date (≈ 0 octet par ligne) |
| `mesure_minute`, `mesure_heure` : clé (patient_id, type, minute/heure) + BRIN | tendance d'un patient (`/api/tendance`), purge |
| `sejour (unite, chambre) WHERE sortie IS NULL` (partiel) | séjours en cours au démarrage et sur `/api/sejours` |
| `alerte (debut) WHERE fin IS NULL` (partiel) | alertes actives au démarrage et sur `/api/alertes/actives` |

Plus d'index B-tree sur `mesure` : il pesait 67 octets par ligne, plus que la ligne elle-même (D-23).

## Volumétrie

| Hypothèse | Valeur |
| --- | --- |
| Patients | 1000 |
| Mesures par seconde (6 paramètres, fréquences propres) | ≈ 2 300 |
| Taille d'une mesure (PostgreSQL, mesurée) | **52 octets** (212 avant l'ADR 0016), soit ≈ 10 Go par jour |
| Résumé par minute / par heure | 122 / 111 octets ; ≈ 1 Go / 16 Mo par jour |
| Place totale | bornée par `conservation.limiteTotale` (2 Go par défaut, 20 Go conseillés sur un VPS à 1000 patients) |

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
