\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout='30s';
SET LOCAL lock_timeout='1s';
SET LOCAL idle_in_transaction_session_timeout='10s';
SET LOCAL max_parallel_workers_per_gather=0;
SET LOCAL work_mem='8MB';
SET LOCAL jit=off;
SELECT current_setting('transaction_read_only'),current_setting('server_version'),extversion,
 current_setting('max_connections'),current_setting('autovacuum'),now() FROM pg_extension WHERE extname='vector';
SELECT max(version::int) FILTER(WHERE success),count(*) FILTER(WHERE NOT success),
 count(*) FILTER(WHERE success AND version IN ('95','96')) FROM flyway_schema_history WHERE version ~ '^[0-9]+$';
SELECT country,generation,sha256,object_version FROM place_catalog_releases;
SELECT n_live_tup,n_dead_tup,last_autovacuum,last_autoanalyze,pg_table_size(relid),pg_indexes_size(relid)
 FROM pg_stat_user_tables WHERE relname='places';
SELECT indexrelname,pg_relation_size(indexrelid),pg_get_expr(i.indpred,i.indrelid),idx_scan
 FROM pg_stat_user_indexes s JOIN pg_index i USING(indexrelid) WHERE s.relname='places' AND indexrelname LIKE '%embedding%';
SELECT format_type(atttypid,atttypmod) FROM pg_attribute WHERE attrelid='places'::regclass AND attname='embedding';
SELECT wal_bytes,stats_reset FROM pg_stat_wal;
SELECT count(*) FILTER(WHERE NOT granted) AS waiting FROM pg_locks WHERE relation='places'::regclass;
SELECT country,source,count(*) AS total,count(*) FILTER(WHERE active AND merged_into_id IS NULL) AS core,
 count(*) FILTER(WHERE NOT active) AS inactive,count(merged_into_id) AS linked,
 count(*) FILTER(WHERE deactivated_reason='policy') AS policy,count(enriched_at) AS enriched,
 count(enrich_input_fp) AS enrich_fp,count(embedding) AS vectors,count(embedding_text_fp) AS vector_fp,
 count(image_url) AS photos,count(image_license) AS licenses,
 count(*) FILTER(WHERE created_at>='2026-12-03 17:27+09') AS new_since_candidate,
 count(*) FILTER(WHERE updated_at>='2026-12-03 17:27+09') AS changed_since_candidate
 FROM places GROUP BY country,source ORDER BY 1,2;
SELECT p.country,count(*),count(DISTINCT r.place_id) FROM place_source_refs r JOIN places p ON p.id=r.place_id GROUP BY 1;
SELECT p.country,i.source,i.status,i.usage,count(*),count(i.license),count(i.credit),count(i.checked_at)
 FROM place_images i JOIN places p ON p.id=i.place_id GROUP BY 1,2,3,4;
SELECT p.country,r.provider_stage,count(*),count(*) FILTER(WHERE r.claimed_until>now())
 FROM place_enrich_requests r JOIN places p ON p.id=r.place_id GROUP BY 1,2;
SELECT provider,sum(calls),sum(failed_calls) FROM api_call_usage WHERE day>=current_date-1 GROUP BY 1;
SELECT 'steps',count(*),count(*) FILTER(WHERE p.id IS NULL) FROM itinerary_steps r LEFT JOIN places p ON p.id=r.place_id WHERE r.place_id IS NOT NULL
 UNION ALL SELECT 'alternatives',count(*),count(*) FILTER(WHERE p.id IS NULL) FROM alternative_options r LEFT JOIN places p ON p.id=r.place_id WHERE r.place_id IS NOT NULL
 UNION ALL SELECT 'covers',count(*),count(*) FILTER(WHERE p.id IS NULL) FROM itineraries r LEFT JOIN places p ON p.id=r.cover_place_id WHERE r.cover_place_id IS NOT NULL;
ROLLBACK;
