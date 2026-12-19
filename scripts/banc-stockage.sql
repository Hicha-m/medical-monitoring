-- Banc du stockage compact (ADR 0016, D-23) : octets réellement occupés par ligne (table + index) à chaque niveau
-- de détail, et coût de l'agrégation horaire. Ces mesures donnent les constantes OCTETS_* de PostgresFabrique.
-- Lancer : PGPASSWORD=medmon psql -h localhost -U medmon medmon -f scripts/banc-stockage.sql   (vide les tables !)
\timing on
TRUNCATE mesure, mesure_minute, mesure_heure;
-- 1 h de mesures pour 1000 patients au rythme réel (FC+SpO2 1 Hz, FR 4 s, PA 30 s x2, T 60 s) ≈ 8,4 M lignes.
-- Identifiant patient = IPP de 9 chiffres, comme le générateur de patients.
INSERT INTO mesure (horodatage, valeur, type, patient_id)
SELECT timestamptz '2026-12-18 08:00:00+00' + make_interval(secs => s), 60 + random()*40, t.code, (400000000 + p)::text
FROM generate_series(1,1000) p, generate_series(0,3599) s,
 (VALUES (1,1),(2,1),(5,4),(3,30),(4,30),(6,60)) t(code,per)
WHERE s % t.per = 0
ORDER BY s;
VACUUM ANALYZE mesure;
-- Avec l'index B-tree (patient, type, horodatage) de l'ancien schéma, pour comparer (D-23) : ~67 octets de plus par ligne.
CREATE INDEX banc_btree ON mesure (patient_id, type, horodatage);
SELECT pg_relation_size('banc_btree') / count(*) octets_index_btree_par_ligne FROM mesure;
SELECT count(*) FROM mesure WHERE patient_id = '400000500' AND type = 1
  AND horodatage BETWEEN '2026-12-18 08:50:00+00' AND '2026-12-18 09:00:00+00';   -- 10 min avec B-tree
DROP INDEX banc_btree;
SELECT count(*) FROM mesure WHERE patient_id = '400000500' AND type = 1
  AND horodatage BETWEEN '2026-12-18 08:50:00+00' AND '2026-12-18 09:00:00+00';   -- 10 min, BRIN seul
SELECT count(*) FROM mesure WHERE patient_id = '400000500' AND type = 1
  AND horodatage BETWEEN '2026-12-18 08:59:00+00' AND '2026-12-18 09:00:00+00';   -- 1 min, BRIN seul
SELECT count(*) lignes, pg_size_pretty(pg_total_relation_size('mesure')) total,
       pg_total_relation_size('mesure') / count(*) octets_par_ligne,
       pg_relation_size('mesure') / count(*) octets_table_seule FROM mesure;
-- Résumé par minute de l'heure entière (requête de JdbcMesureRepository)
INSERT INTO mesure_minute (patient_id, type, minute, minimum, maximum, moyenne, nombre)
SELECT patient_id, type, date_trunc('minute', horodatage), MIN(valeur), MAX(valeur), AVG(valeur), COUNT(*)
FROM mesure GROUP BY patient_id, type, date_trunc('minute', horodatage)
ON CONFLICT (patient_id, type, minute) DO NOTHING;
VACUUM ANALYZE mesure_minute;
SELECT count(*) lignes, pg_size_pretty(pg_total_relation_size('mesure_minute')) total,
       pg_total_relation_size('mesure_minute') / count(*) octets_par_ligne FROM mesure_minute;
-- Résumé par heure à partir des minutes, répété 24 fois (heures décalées) pour avoir assez de lignes à mesurer
INSERT INTO mesure_heure (patient_id, type, heure, minimum, maximum, moyenne, nombre)
SELECT patient_id, type, date_trunc('hour', minute) + make_interval(hours => h), MIN(minimum), MAX(maximum),
       SUM(moyenne * nombre) / SUM(nombre), SUM(nombre)
FROM mesure_minute, generate_series(0, 23) h GROUP BY patient_id, type, date_trunc('hour', minute), h
ON CONFLICT (patient_id, type, heure) DO NOTHING;
VACUUM ANALYZE mesure_heure;
SELECT count(*) lignes, pg_size_pretty(pg_total_relation_size('mesure_heure')) total,
       pg_total_relation_size('mesure_heure') / count(*) octets_par_ligne FROM mesure_heure;
-- Statistique utilisée par le budget (n_live_tup) comparée au vrai nombre
SELECT relname, n_live_tup FROM pg_stat_user_tables WHERE relname LIKE 'mesure%' ORDER BY relname;
-- Purge d'une minute (~140 000 lignes) par lots de 5000, par ctid
DO $$ DECLARE n int; t0 timestamptz := clock_timestamp(); tot int := 0; BEGIN
 LOOP DELETE FROM mesure WHERE ctid IN (SELECT ctid FROM mesure WHERE horodatage < '2026-12-18 08:01:00+00' LIMIT 5000);
  GET DIAGNOSTICS n = ROW_COUNT; tot := tot + n; EXIT WHEN n < 5000; END LOOP;
 RAISE NOTICE 'purge de % lignes en % ms', tot, round(extract(epoch from clock_timestamp() - t0) * 1000);
END $$;
