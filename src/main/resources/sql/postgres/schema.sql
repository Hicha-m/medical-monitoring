-- Schéma PostgreSQL de medical-monitoring. Idempotent : peut être rejoué à chaque démarrage.

-- Mesures brutes, format compact (ADR 0016) : 52 octets par ligne tout compris, contre 212 auparavant (D-23).
--  - pas d'identifiant de ligne : personne ne désigne une mesure isolée ; la purge passe par ctid ;
--  - type en SMALLINT (code de TypeParametre, table type_parametre ci-dessous) au lieu du nom en texte ;
--  - valeur en REAL (7 chiffres significatifs : largement assez pour 37,2 °C ou 98 %) ;
--  - ni chambre ni appareil : ils sont dans le séjour du patient (table sejour), inutile de les répéter
--    à chaque mesure. Les colonnes de 8 octets d'abord : pas d'octets de remplissage.
-- Une base créée avant ce format est migrée au démarrage : l'ancienne table est renommée mesure_v1 (voir FabriqueJdbc).
CREATE TABLE IF NOT EXISTS mesure (
    horodatage TIMESTAMPTZ NOT NULL,
    valeur     REAL        NOT NULL,
    type       SMALLINT    NOT NULL,
    patient_id TEXT        NOT NULL
);

-- Pas d'index B-tree (patient, type, horodatage) : il pesait 67 octets par ligne, plus que la ligne elle-même.
-- L'historique ne lit les mesures brutes que sur une fenêtre courte (10 min au plus) et l'index BRIN sur
-- l'horodatage (plus bas) suffit : 10 ms pour 1 minute, 100 ms pour 10 minutes à 1000 patients (D-23).
-- Au-delà, l'écran lit les résumés par minute, qui ont leur clé primaire.

-- Libellés des codes de paramètres, pour lire les tables à la main (SELECT ... JOIN type_parametre).
CREATE TABLE IF NOT EXISTS type_parametre (
    code  SMALLINT PRIMARY KEY,
    nom   TEXT     NOT NULL,
    unite TEXT     NOT NULL
);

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

-- Conservation (ADR 0014, ADR 0016) : trois niveaux de détail, du plus fin au plus ancien.
-- Index BRIN sur l'horodatage : quelques dizaines de Ko pour des centaines de millions de lignes, presque gratuit
-- à l'insertion (les mesures arrivent dans l'ordre du temps). Sert l'historique, l'agrégation et la purge.
CREATE INDEX IF NOT EXISTS idx_mesure2_horodatage_brin ON mesure USING BRIN (horodatage);

-- Résumé par minute (min, max, moyenne, nombre) : ce qui reste des mesures brutes une fois purgées.
CREATE TABLE IF NOT EXISTS mesure_minute (
    minute     TIMESTAMPTZ NOT NULL,
    minimum    REAL        NOT NULL,
    maximum    REAL        NOT NULL,
    moyenne    REAL        NOT NULL,
    type       SMALLINT    NOT NULL,
    nombre     SMALLINT    NOT NULL,
    patient_id TEXT        NOT NULL,
    PRIMARY KEY (patient_id, type, minute)
);

CREATE INDEX IF NOT EXISTS idx_mesure_minute2_minute ON mesure_minute USING BRIN (minute);

-- Résumé par heure : quand le budget total est atteint, les minutes les plus anciennes ne survivent qu'ici.
CREATE TABLE IF NOT EXISTS mesure_heure (
    heure      TIMESTAMPTZ NOT NULL,
    minimum    REAL        NOT NULL,
    maximum    REAL        NOT NULL,
    moyenne    REAL        NOT NULL,
    type       SMALLINT    NOT NULL,
    nombre     INTEGER     NOT NULL,
    patient_id TEXT        NOT NULL,
    PRIMARY KEY (patient_id, type, heure)
);

CREATE INDEX IF NOT EXISTS idx_mesure_heure_heure ON mesure_heure USING BRIN (heure);
