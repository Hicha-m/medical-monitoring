-- Schéma SQLite de medical-monitoring, équivalent à sql/postgres/schema.sql. Idempotent.
-- Instants en microsecondes depuis 1970 (INTEGER).

CREATE TABLE IF NOT EXISTS mesure (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    appareil_id TEXT    NOT NULL,
    patient_id  TEXT    NOT NULL,
    chambre     TEXT    NOT NULL,
    type        TEXT    NOT NULL,
    valeur      REAL    NOT NULL,
    horodatage  INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_mesure_patient_type_horodatage
    ON mesure (patient_id, type, horodatage);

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

-- Conservation (ADR 0014). SQLite n'a pas d'index BRIN : index B-tree classique sur l'horodatage.
CREATE INDEX IF NOT EXISTS idx_mesure_horodatage ON mesure (horodatage);

CREATE TABLE IF NOT EXISTS mesure_minute (
    patient_id TEXT    NOT NULL,
    type       TEXT    NOT NULL,
    minute     INTEGER NOT NULL,
    chambre    TEXT    NOT NULL,
    minimum    REAL    NOT NULL,
    maximum    REAL    NOT NULL,
    moyenne    REAL    NOT NULL,
    nombre     INTEGER NOT NULL,
    PRIMARY KEY (patient_id, type, minute)
);

CREATE INDEX IF NOT EXISTS idx_mesure_minute_minute ON mesure_minute (minute);
