-- Banc D-26 : taille d'un bloc d'une minute (2 octets de décalage + 2 octets de valeur par mesure)
-- 1000 patients x 60 minutes x 6 paramètres. Lancer : psql -U medmon -d medmon -f scripts/banc-blocs.sql
\timing on
DROP TABLE IF EXISTS eb;
CREATE TABLE eb (debut timestamptz NOT NULL, type smallint NOT NULL, patient_id text NOT NULL, valeurs bytea NOT NULL);
CREATE INDEX ON eb USING BRIN (debut);
INSERT INTO eb
SELECT timestamptz '2026-12-18 08:00+00' + make_interval(mins => m), t.code, (400000000+p)::text,
       (SELECT string_agg(int2send((i*600/t.n)::smallint) || int2send((600 + (random()*40)::int)::smallint), ''::bytea) FROM generate_series(0, t.n-1) i)
FROM generate_series(0,59) m, generate_series(1,1000) p, (VALUES (1,60),(2,60),(5,15),(3,2),(4,2),(6,1)) t(code,n);
VACUUM ANALYZE eb;
SELECT count(*) blocs, pg_total_relation_size('eb') total, pg_total_relation_size('eb')/count(*) octets_par_bloc,
       round(pg_total_relation_size('eb')::numeric / (1000*60*140), 2) octets_par_mesure FROM eb;
SELECT count(*) FROM eb WHERE patient_id='400000500' AND type=1 AND debut BETWEEN '2026-12-18 08:50+00' AND '2026-12-18 09:00+00';
DROP TABLE eb;
