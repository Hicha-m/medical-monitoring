-- Schéma SQLite de medical-monitoring, équivalent à sql/postgres/schema.sql. Idempotent.
-- Instants en microsecondes depuis 1970 (INTEGER).

-- Mesures brutes, format compact (ADR 0016) : sans identifiant de ligne déclaré (la purge passe par rowid),
-- type en code entier, ni chambre ni appareil (ils sont dans le séjour). Voir sql/postgres/schema.sql.
CREATE TABLE IF NOT EXISTS mesure (
    horodatage INTEGER NOT NULL,
    valeur     REAL    NOT NULL,
    type       INTEGER NOT NULL,
    patient_id TEXT    NOT NULL
);

-- Un seul index, sur l'horodatage (plus bas) : comme PostgreSQL, l'historique ne lit que des fenêtres courtes.

CREATE TABLE IF NOT EXISTS type_parametre (
    code  INTEGER PRIMARY KEY,
    nom   TEXT    NOT NULL,
    unite TEXT    NOT NULL
);

CREATE TABLE IF NOT EXISTS alerte (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    patient_id           TEXT    NOT NULL,
    chambre              TEXT    NOT NULL,
    type                 TEXT    NOT NULL,
    niveau               TEXT    NOT NULL,
    gravite              TEXT    NOT NULL DEFAULT 'AVERTISSEMENT',
    valeur_declenchement REAL    NOT NULL,
    debut                INTEGER NOT NULL,
    fin                  INTEGER NULL
);

CREATE INDEX IF NOT EXISTS idx_alerte_active ON alerte (debut) WHERE fin IS NULL;

-- Acquittement (les ALTER déjà appliqués sont ignorés au démarrage).
ALTER TABLE alerte ADD COLUMN acquittee_par TEXT NULL;
ALTER TABLE alerte ADD COLUMN acquittee_a INTEGER NULL;

CREATE TABLE IF NOT EXISTS journal_audit (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    horodatage  INTEGER NOT NULL,
    utilisateur TEXT    NULL,
    action      TEXT    NOT NULL,
    detail      TEXT    NULL,
    adresse     TEXT    NULL
);

-- Conservation (ADR 0014, ADR 0016). SQLite n'a pas d'index BRIN : index B-tree classique sur l'horodatage.
CREATE INDEX IF NOT EXISTS idx_mesure2_horodatage ON mesure (horodatage);

CREATE TABLE IF NOT EXISTS mesure_minute (
    minute     INTEGER NOT NULL,
    minimum    REAL    NOT NULL,
    maximum    REAL    NOT NULL,
    moyenne    REAL    NOT NULL,
    type       INTEGER NOT NULL,
    nombre     INTEGER NOT NULL,
    patient_id TEXT    NOT NULL,
    PRIMARY KEY (patient_id, type, minute)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_mesure_minute2_minute ON mesure_minute (minute);

CREATE TABLE IF NOT EXISTS mesure_heure (
    heure      INTEGER NOT NULL,
    minimum    REAL    NOT NULL,
    maximum    REAL    NOT NULL,
    moyenne    REAL    NOT NULL,
    type       INTEGER NOT NULL,
    nombre     INTEGER NOT NULL,
    patient_id TEXT    NOT NULL,
    PRIMARY KEY (patient_id, type, heure)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_mesure_heure_heure ON mesure_heure (heure);
