# Base de données

Les **mesures**, rangées par **blocs d'une minute** (4 octets par mesure, ADR 0018), leur **résumé par minute** et
**par heure** (ADR 0014, ADR 0016), les mesures gardées **autour de chaque alerte** et le **bilan de chaque séjour**
(à vie, ADR 0018), les **patients** et leurs **séjours** (ADR 0017), les **alertes** (lues au démarrage pour
reprendre les alertes en cours, avec l'acquittement) et le **journal d'audit**. Le même schéma existe pour PostgreSQL
(`src/main/resources/sql/postgres/schema.sql`) et SQLite (`.../sqlite/schema.sql`) ; le choix se fait par `db.type`.
La place des mesures est bornée par des budgets réglables (`conservation.limiteBrutes=1Go`, `limiteTotale=2Go`).

## Schéma actuel

```mermaid
erDiagram
    PATIENT ||--o{ SEJOUR : "séjourne"
    SEJOUR ||..o{ MESURE : "patient_id + période"
    TYPE_PARAMETRE ||--o{ MESURE : "type"
    MESURE ||..o| MESURE_BLOC : "rangées chaque minute"
    MESURE_BLOC ||..o| MESURE_MINUTE : "résumées"
    ALERTE ||--o{ ALERTE_CONTEXTE : "mesures autour"
    SEJOUR ||--o| BILAN_SEJOUR : "bilan à la sortie"
    SEJOUR ||--o{ MOUVEMENT : "places successives"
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
    MOUVEMENT {
        bigint numero PK
        text sejour_id "séjour"
        timestamptz debut
        text unite
        text chambre
        text lit
        text appareil_id
    }
    MESURE {
        timestamptz horodatage "en attente 2-3 min"
        real valeur
        smallint type "code"
        text patient_id "IPP"
    }
    MESURE_BLOC {
        timestamptz debut "début de la minute"
        smallint type
        text patient_id
        bytea valeurs "4 octets par mesure"
    }
    ALERTE_CONTEXTE {
        bigint alerte_id FK
        timestamptz debut
        smallint type "0 = témoin"
        bytea valeurs "±5 min, tous paramètres"
    }
    BILAN_SEJOUR {
        text sejour_id PK
        smallint type PK
        timestamptz debut
        int pas_secondes "60 s à 6 h selon la durée"
        real minimum
        real maximum
        real moyenne
        bigint nombre
        bytea points "≈ 200 × (min, max, moy)"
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
| `mesure_bloc USING BRIN (debut)` | historique ≤ 10 min (≈ 9 ms à 1000 patients), purge par date (≈ 0 octet par ligne) |
| `alerte_contexte (alerte_id)` | « Revoir » une alerte |
| `mesure_minute`, `mesure_heure` : clé (patient_id, type, minute/heure) + BRIN | tendance d'un patient (`/api/tendance`), purge |
| `sejour (unite, chambre) WHERE sortie IS NULL` (partiel) | séjours en cours au démarrage et sur `/api/sejours` |
| `alerte (debut) WHERE fin IS NULL` (partiel) | alertes actives au démarrage et sur `/api/alertes/actives` |

Plus d'index B-tree sur `mesure` : il pesait 67 octets par ligne, plus que la ligne elle-même (D-23).

### Identités chiffrées et révocations

- `patient` : les colonnes nominatives contiennent `c1:…` (AES-256-GCM, [ADR 0021](adr/0021-chiffrement-au-repos.md)).
  `date_naissance` ne garde que l'année (1er janvier) ; la date complète est dans `naissance`, chiffrée. Une recherche par
  nom se fait donc dans le programme, pas en SQL.
- `revocation (appareil_id, serie, motif, revoque_par, revoque_le)` : certificats refusés, `serie = '*'` pour tous ceux
  de l'appareil ([ADR 0020](adr/0020-revocation.md)).
- `reglage_seuil (sejour_id, type, minimum, maximum, critique_min, critique_max, regle_par, regle_le)` : seuils réglés à
  la main par un médecin ; sans ligne, ceux de la pathologie ([ADR 0025](adr/0025-seuils-reglables.md)).
  `sejour_id = '*'` : seuil de tout le service ([ADR 0027](adr/0027-seuils-du-service.md)).

## Volumétrie

| Hypothèse | Valeur |
| --- | --- |
| Patients | 1000 |
| Mesures par seconde (6 paramètres, fréquences propres) | ≈ 2 300 |
| Taille d'une mesure (PostgreSQL, mesurée) | **6,5 octets** en bloc (52 avant l'ADR 0018, 212 avant l'ADR 0016), soit ≈ 1,3 Go par jour |
| Gardé à vie | alerte ≈ 200 o + contexte ≈ 5 Ko ; bilan ≈ 9 Ko par séjour |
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
