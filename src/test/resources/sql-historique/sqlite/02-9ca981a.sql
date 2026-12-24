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
