\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '2s';
SELECT format(
 $audit$SELECT %1$L AS relation, count(*) AS refs, count(*) FILTER (WHERE p.id IS NULL) AS orphans,
        md5(string_agg(r.id::text||':'||r.%3$I::text, ',' ORDER BY r.id)) AS refs_digest,
        md5(string_agg(r.id::text||':'||r.%3$I::text, ',' ORDER BY r.id)
            FILTER (WHERE p.id IS NULL)) AS orphan_digest
 FROM %2$s r LEFT JOIN public.places p ON p.id=r.%3$I
 WHERE r.%3$I IS NOT NULL$audit$,
 label, to_regclass('public.'||table_name), column_name)
FROM (VALUES ('itinerary_steps','itinerary_steps','place_id'),
             ('alternative_options','alternative_options','place_id'),
             ('itineraries','itineraries','cover_place_id'),
             ('user_place_wishlists','user_place_wishlists','place_id')) AS v(label,table_name,column_name)
WHERE EXISTS (SELECT FROM information_schema.columns
              WHERE table_schema='public' AND columns.table_name=v.table_name AND columns.column_name=v.column_name)
\gexec
SELECT country, count(*) AS places,
       count(*) FILTER (WHERE enriched_at IS NOT NULL) AS enriched,
       count(*) FILTER (WHERE vector_dims(embedding)=768 AND l2_norm(embedding)>0) AS embedded
FROM public.places WHERE country IN ('KR','JP','CN','TW','VN') GROUP BY country ORDER BY country;
ROLLBACK;
