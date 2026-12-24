-- Schéma PostgreSQL de medical-monitoring. Idempotent : peut être rejoué à chaque démarrage.

CREATE TABLE IF NOT EXISTS mesure (
    id          BIGSERIAL PRIMARY KEY,
    appareil_id TEXT             NOT NULL,
    patient_id  TEXT             NOT NULL,
    chambre     TEXT             NOT NULL,
    type        TEXT             NOT NULL,
    valeur      DOUBLE PRECISION NOT NULL,
    horodatage  TIMESTAMPTZ      NOT NULL
);

-- Sert la requête d'historique : WHERE patient_id = ? AND type = ? AND horodatage BETWEEN ? AND ?
CREATE INDEX IF NOT EXISTS idx_mesure_patient_type_horodatage
    ON mesure (patient_id, type, horodatage);

CREATE TABLE IF NOT EXISTS alerte (
    id                  BIGSERIAL PRIMARY KEY,
    patient_id          TEXT             NOT NULL,
    chambre             TEXT             NOT NULL,
    type                TEXT             NOT NULL,
    niveau              TEXT             NOT NULL,
    gravite             TEXT             NOT NULL DEFAULT 'AVERTISSEMENT',
    valeur_declenchement DOUBLE PRECISION NOT NULL,
    debut               TIMESTAMPTZ      NOT NULL,
    fin                 TIMESTAMPTZ      NULL
);

-- Bases créées avant l'ajout de la gravité (AVERTISSEMENT ou CRITIQUE)
ALTER TABLE alerte ADD COLUMN IF NOT EXISTS gravite TEXT NOT NULL DEFAULT 'AVERTISSEMENT';

-- Index partiel : actives() ne lit que les alertes non fermées
CREATE INDEX IF NOT EXISTS idx_alerte_active ON alerte (debut) WHERE fin IS NULL;

-- Acquittement : quel soignant a pris l'alerte en compte, et quand (partagé par tous les écrans).
ALTER TABLE alerte ADD COLUMN IF NOT EXISTS acquittee_par TEXT NULL;
ALTER TABLE alerte ADD COLUMN IF NOT EXISTS acquittee_a TIMESTAMPTZ NULL;

-- Journal d'audit (ajout seulement) : connexions, refus, acquittements. Traçabilité des accès.
CREATE TABLE IF NOT EXISTS journal_audit (
    id          BIGSERIAL   PRIMARY KEY,
    horodatage  TIMESTAMPTZ NOT NULL,
    utilisateur TEXT        NULL,
    action      TEXT        NOT NULL,
    detail      TEXT        NULL,
    adresse     TEXT        NULL
);

-- Conservation (ADR 0014) : les mesures brutes sont purgées après quelques heures, il reste un résumé par minute.
-- Index BRIN sur l'horodatage : quelques dizaines de Ko pour des centaines de millions de lignes, presque gratuit
-- à l'insertion (les mesures arrivent dans l'ordre du temps). Sert l'agrégation et la purge, qui lisent par date.
CREATE INDEX IF NOT EXISTS idx_mesure_horodatage_brin ON mesure USING BRIN (horodatage);

CREATE TABLE IF NOT EXISTS mesure_minute (
    patient_id TEXT             NOT NULL,
    type       TEXT             NOT NULL,
    minute     TIMESTAMPTZ      NOT NULL,
    chambre    TEXT             NOT NULL,
    minimum    DOUBLE PRECISION NOT NULL,
    maximum    DOUBLE PRECISION NOT NULL,
    moyenne    DOUBLE PRECISION NOT NULL,
    nombre     INTEGER          NOT NULL,
    PRIMARY KEY (patient_id, type, minute)
);

CREATE INDEX IF NOT EXISTS idx_mesure_minute_minute ON mesure_minute USING BRIN (minute);
