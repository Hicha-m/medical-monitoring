-- Migration 001 (ADR 0030), équivalente à sql/postgres/migrations/001_socle.sql. NE PLUS MODIFIER : ajouter une migration.
-- SQLite n'a pas « ADD COLUMN IF NOT EXISTS » : pour cette migration seulement, une colonne déjà présente est ignorée.
-- Instants en microsecondes depuis 1970 (INTEGER).

-- Mesures brutes, format compact (ADR 0016) : sans identifiant de ligne déclaré (la purge passe par rowid),
-- type en code entier, ni chambre ni appareil (ils sont dans le séjour). Voir la version PostgreSQL.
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

-- Bases créées avant l'ajout de la gravité (oubli de l'ancien script : une base du tout premier schéma ne démarrait plus).
ALTER TABLE alerte ADD COLUMN gravite TEXT NOT NULL DEFAULT 'AVERTISSEMENT';

CREATE INDEX IF NOT EXISTS idx_alerte_active ON alerte (debut) WHERE fin IS NULL;

-- Acquittement (les colonnes déjà présentes sont ignorées).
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

-- Patients et séjours (ADR 0017), transmis par le SIH (admission, sortie). Jamais purgés avec les mesures.
-- L'identité est ici seulement : les mesures ne portent que l'IPP (pseudonymisation des mesures).
CREATE TABLE IF NOT EXISTS patient (
    ipp                TEXT PRIMARY KEY,
    nom                TEXT NOT NULL,
    prenom             TEXT NOT NULL,
    sexe               TEXT NOT NULL,
    date_naissance     TEXT NOT NULL,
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
    admission     INTEGER NOT NULL,
    sortie_prevue INTEGER NULL,
    sortie        INTEGER NULL,
    motif_sortie  TEXT NULL
);

-- Index partiel : enCours() ne lit que les séjours sans date de sortie.
CREATE INDEX IF NOT EXISTS idx_sejour_en_cours ON sejour (unite) WHERE sortie IS NULL;
CREATE INDEX IF NOT EXISTS idx_sejour_ipp ON sejour (ipp);

-- Mesures rangées par blocs d'une minute (ADR 0018) : une ligne par patient, paramètre et minute, 4 octets par
-- mesure (décalage en dixièmes de seconde, valeur en dixièmes). La table « mesure » ne garde que les 2 ou 3
-- dernières minutes, le temps qu'elles soient complètes.
CREATE TABLE IF NOT EXISTS mesure_bloc (
    debut      INTEGER     NOT NULL,
    type       SMALLINT    NOT NULL,
    patient_id TEXT        NOT NULL,
    valeurs    BLOB        NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_mesure_bloc_debut ON mesure_bloc (debut);

-- Mesures de tous les paramètres du patient, 5 minutes avant et après le début de chaque alerte, gardées avec elle.
-- Type 0 : ligne témoin « contexte déjà capturé » (même sans mesure).
CREATE TABLE IF NOT EXISTS alerte_contexte (
    alerte_id INTEGER     NOT NULL,
    debut     INTEGER     NOT NULL,
    type      SMALLINT    NOT NULL,
    valeurs   BLOB        NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_alerte_contexte ON alerte_contexte (alerte_id);

-- Bilan de chaque séjour terminé, gardé à vie : environ 200 points (min, max, moyenne) par paramètre.
-- Type 0 : séjour sans aucune mesure (ne pas le recalculer).
CREATE TABLE IF NOT EXISTS bilan_sejour (
    sejour_id    TEXT        NOT NULL,
    type         SMALLINT    NOT NULL,
    debut        INTEGER     NOT NULL,
    pas_secondes INTEGER     NOT NULL,
    minimum      REAL        NOT NULL,
    maximum      REAL        NOT NULL,
    moyenne      REAL        NOT NULL,
    nombre       INTEGER     NOT NULL,
    points       BLOB        NOT NULL,
    PRIMARY KEY (sejour_id, type)
) WITHOUT ROWID;

-- Identités chiffrées (ADR 0021) : les colonnes nominatives contiennent « c1:... » (AES-256-GCM). date_naissance ne
-- garde alors que l'année (1er janvier) ; la date complète est ici, chiffrée.
ALTER TABLE patient ADD COLUMN naissance TEXT NULL;

-- Certificats d'appareils révoqués (ADR 0020). serie = '*' : tous les certificats de l'appareil.
CREATE TABLE IF NOT EXISTS revocation (
    appareil_id TEXT NOT NULL,
    serie       TEXT NOT NULL,
    motif       TEXT NULL,
    revoque_par TEXT NULL,
    revoque_le  INTEGER NOT NULL,
    PRIMARY KEY (appareil_id, serie)
);

-- Seuils d'alerte réglés à la main pour un séjour (ADR 0025) ; sans ligne, ceux de la pathologie s'appliquent.
-- sejour_id '*' : seuil de tout le service, à la place de la configuration (ADR 0027).
-- critique_min / critique_max NULL : pas de limite critique de ce côté.
CREATE TABLE IF NOT EXISTS reglage_seuil (
    sejour_id    TEXT     NOT NULL,
    type         SMALLINT NOT NULL,
    minimum      REAL NOT NULL,
    maximum      REAL NOT NULL,
    critique_min REAL NULL,
    critique_max REAL NULL,
    regle_par    TEXT     NOT NULL,
    regle_le     INTEGER NOT NULL,
    PRIMARY KEY (sejour_id, type)
);

-- Parcours de chaque séjour (ADR 0028) : une ligne par place occupée (service, chambre, lit, moniteur). Un transfert
-- ajoute une ligne ; la table sejour ne garde que la place actuelle.
CREATE TABLE IF NOT EXISTS mouvement (
    numero      INTEGER PRIMARY KEY,
    sejour_id   TEXT NOT NULL,
    debut       INTEGER NOT NULL,
    unite       TEXT NOT NULL,
    chambre     TEXT NOT NULL,
    lit         TEXT NOT NULL,
    appareil_id TEXT NULL
);

CREATE INDEX IF NOT EXISTS idx_mouvement_sejour ON mouvement (sejour_id);
