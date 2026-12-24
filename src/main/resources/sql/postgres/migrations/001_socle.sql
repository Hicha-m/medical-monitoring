-- Migration 001 (ADR 0034) : tout le schéma d'avant la numérotation. NE PLUS MODIFIER : ajouter une migration.
-- Seule migration écrite en « IF NOT EXISTS » : une base créée par une version antérieure n'a pas de numéro, on ne sait
-- pas ce qui lui manque. Ce script crée une base neuve et complète une base ancienne sans toucher à ses données.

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

-- Patients et séjours (ADR 0017), transmis par le SIH (admission, sortie). Jamais purgés avec les mesures.
-- L'identité est ici seulement : les mesures ne portent que l'IPP (pseudonymisation des mesures).
CREATE TABLE IF NOT EXISTS patient (
    ipp                TEXT PRIMARY KEY,
    nom                TEXT NOT NULL,
    prenom             TEXT NOT NULL,
    sexe               TEXT NOT NULL,
    date_naissance     DATE NOT NULL,
    nir                TEXT NULL,
    groupe_sanguin     TEXT NULL,
    taille_cm          INTEGER NULL,
    poids_kg           REAL NULL,
    telephone          TEXT NULL,
    adresse            TEXT NULL,
    code_postal        TEXT NULL,
    ville              TEXT NULL,
    allergies          TEXT NULL,
    antecedents        TEXT NULL,
    traitement         TEXT NULL,
    medecin_traitant   TEXT NULL,
    personne_prevenir  TEXT NULL,
    lien_prevenir      TEXT NULL,
    telephone_prevenir TEXT NULL
);

CREATE TABLE IF NOT EXISTS sejour (
    id            TEXT PRIMARY KEY,
    ipp           TEXT NOT NULL REFERENCES patient (ipp),
    unite         TEXT NOT NULL,
    chambre       TEXT NOT NULL,
    lit           TEXT NOT NULL,
    appareil_id   TEXT NULL,
    pathologie    TEXT NOT NULL,
    motif         TEXT NOT NULL,
    medecin       TEXT NULL,
    mode_entree   TEXT NULL,
    admission     TIMESTAMPTZ NOT NULL,
    sortie_prevue TIMESTAMPTZ NULL,
    sortie        TIMESTAMPTZ NULL,
    motif_sortie  TEXT NULL
);

-- Index partiel : enCours() ne lit que les séjours sans date de sortie.
CREATE INDEX IF NOT EXISTS idx_sejour_en_cours ON sejour (unite) WHERE sortie IS NULL;
CREATE INDEX IF NOT EXISTS idx_sejour_ipp ON sejour (ipp);

-- Mesures rangées par blocs d'une minute (ADR 0018) : une ligne par patient, paramètre et minute, 4 octets par
-- mesure (décalage en dixièmes de seconde, valeur en dixièmes). La table « mesure » ne garde que les 2 ou 3
-- dernières minutes, le temps qu'elles soient complètes.
CREATE TABLE IF NOT EXISTS mesure_bloc (
    debut      TIMESTAMPTZ NOT NULL,
    type       SMALLINT    NOT NULL,
    patient_id TEXT        NOT NULL,
    valeurs    BYTEA       NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_mesure_bloc_debut ON mesure_bloc USING BRIN (debut);

-- Mesures de tous les paramètres du patient, 5 minutes avant et après le début de chaque alerte, gardées avec elle.
-- Type 0 : ligne témoin « contexte déjà capturé » (même sans mesure).
CREATE TABLE IF NOT EXISTS alerte_contexte (
    alerte_id BIGINT      NOT NULL,
    debut     TIMESTAMPTZ NOT NULL,
    type      SMALLINT    NOT NULL,
    valeurs   BYTEA       NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_alerte_contexte ON alerte_contexte (alerte_id);

-- Bilan de chaque séjour terminé, gardé à vie : environ 200 points (min, max, moyenne) par paramètre.
-- Type 0 : séjour sans aucune mesure (ne pas le recalculer).
CREATE TABLE IF NOT EXISTS bilan_sejour (
    sejour_id    TEXT        NOT NULL,
    type         SMALLINT    NOT NULL,
    debut        TIMESTAMPTZ NOT NULL,
    pas_secondes INTEGER     NOT NULL,
    minimum      REAL        NOT NULL,
    maximum      REAL        NOT NULL,
    moyenne      REAL        NOT NULL,
    nombre       BIGINT      NOT NULL,
    points       BYTEA       NOT NULL,
    PRIMARY KEY (sejour_id, type)
);

-- Identités chiffrées (ADR 0021) : les colonnes nominatives contiennent « c1:... » (AES-256-GCM). date_naissance ne
-- garde alors que l'année (1er janvier) ; la date complète est ici, chiffrée.
ALTER TABLE patient ADD COLUMN IF NOT EXISTS naissance TEXT NULL;

-- Certificats d'appareils révoqués (ADR 0020). serie = '*' : tous les certificats de l'appareil.
CREATE TABLE IF NOT EXISTS revocation (
    appareil_id TEXT NOT NULL,
    serie       TEXT NOT NULL,
    motif       TEXT NULL,
    revoque_par TEXT NULL,
    revoque_le  TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (appareil_id, serie)
);

-- Seuils d'alerte réglés à la main pour un séjour (ADR 0025) ; sans ligne, ceux de la pathologie s'appliquent.
-- sejour_id '*' : seuil de tout le service, à la place de la configuration (ADR 0027).
-- critique_min / critique_max NULL : pas de limite critique de ce côté.
CREATE TABLE IF NOT EXISTS reglage_seuil (
    sejour_id    TEXT     NOT NULL,
    type         SMALLINT NOT NULL,
    minimum      DOUBLE PRECISION NOT NULL,
    maximum      DOUBLE PRECISION NOT NULL,
    critique_min DOUBLE PRECISION NULL,
    critique_max DOUBLE PRECISION NULL,
    regle_par    TEXT     NOT NULL,
    regle_le     TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (sejour_id, type)
);

-- Parcours de chaque séjour (ADR 0028) : une ligne par place occupée (service, chambre, lit, moniteur). Un transfert
-- ajoute une ligne ; la table sejour ne garde que la place actuelle.
CREATE TABLE IF NOT EXISTS mouvement (
    numero      BIGSERIAL PRIMARY KEY,
    sejour_id   TEXT NOT NULL,
    debut       TIMESTAMPTZ NOT NULL,
    unite       TEXT NOT NULL,
    chambre     TEXT NOT NULL,
    lit         TEXT NOT NULL,
    appareil_id TEXT NULL
);

CREATE INDEX IF NOT EXISTS idx_mouvement_sejour ON mouvement (sejour_id);
