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
