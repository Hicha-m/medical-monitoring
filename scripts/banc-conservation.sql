-- Banc de la conservation (ADR 0014, D-20) : volume réel d’une heure à 1000 patients, coût de l’agrégation et de la purge.
-- Lancer : PGPASSWORD=medmon psql -h localhost -U medmon medmon -f scripts/banc-conservation.sql   (vide la table mesure !)
\timing on
TRUNCATE mesure, mesure_minute RESTART IDENTITY;
-- 1 h de mesures pour 1000 patients au rythme réel (FC+SpO2 1 Hz, FR 4 s, PA 30 s x2, T 60 s) ≈ 8,4 M lignes
INSERT INTO mesure (appareil_id, patient_id, chambre, type, valeur, horodatage)
SELECT 'APP-'||p, 'PAT-'||p, 'C'||p, t.type, 60 + random()*40, timestamptz '2026-12-18 08:00:00+00' + make_interval(secs => s)
FROM generate_series(1,1000) p, generate_series(0,3599) s,
 (VALUES ('FREQUENCE_CARDIAQUE',1),('SATURATION_OXYGENE',1),('FREQUENCE_RESPIRATOIRE',4),('PRESSION_SYSTOLIQUE',30),('PRESSION_DIASTOLIQUE',30),('TEMPERATURE',60)) t(type,per)
WHERE s % t.per = 0
ORDER BY s;
VACUUM ANALYZE mesure;
SELECT count(*) FROM mesure;
SELECT pg_size_pretty(pg_total_relation_size('mesure')) total, pg_size_pretty(pg_relation_size('idx_mesure_horodatage_brin')) brin;
-- Agrégation d'une plage de 10 minutes (la requête de JdbcMesureRepository)
INSERT INTO mesure_minute (patient_id, type, minute, chambre, minimum, maximum, moyenne, nombre)
SELECT patient_id, type, date_trunc('minute', horodatage), MAX(chambre), MIN(valeur), MAX(valeur), AVG(valeur), COUNT(*)
FROM mesure WHERE horodatage >= '2026-12-18 08:00:00+00' AND horodatage < '2026-12-18 08:10:00+00'
GROUP BY patient_id, type, date_trunc('minute', horodatage) ON CONFLICT (patient_id, type, minute) DO NOTHING;
-- Agrégation de l'heure entière (6 plages)
INSERT INTO mesure_minute (patient_id, type, minute, chambre, minimum, maximum, moyenne, nombre)
SELECT patient_id, type, date_trunc('minute', horodatage), MAX(chambre), MIN(valeur), MAX(valeur), AVG(valeur), COUNT(*)
FROM mesure WHERE horodatage >= '2026-12-18 08:10:00+00' AND horodatage < '2026-12-18 09:00:00+00'
GROUP BY patient_id, type, date_trunc('minute', horodatage) ON CONFLICT (patient_id, type, minute) DO NOTHING;
SELECT count(*) agregats, pg_size_pretty(pg_total_relation_size('mesure_minute')) taille, pg_total_relation_size('mesure_minute')/count(*) octets_par_ligne FROM mesure_minute;
-- Un lot de purge de 5000
DELETE FROM mesure WHERE id IN (SELECT id FROM mesure WHERE horodatage < '2026-12-18 08:01:00+00' LIMIT 5000);
-- Purge d'une minute complète (~138 000 lignes) par lots de 5000
DO $$ DECLARE n int; t0 timestamptz := clock_timestamp(); tot int := 0; BEGIN
 LOOP DELETE FROM mesure WHERE id IN (SELECT id FROM mesure WHERE horodatage < '2026-12-18 08:02:00+00' LIMIT 5000);
  GET DIAGNOSTICS n = ROW_COUNT; tot := tot + n; EXIT WHEN n < 5000; END LOOP;
 RAISE NOTICE 'purgé % lignes en % ms', tot, extract(milliseconds from clock_timestamp()-t0); END $$;
