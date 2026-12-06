-- 대표 URL 보유, 후보 및 상세 API 추가 노출을 구분한다. V74 이상 사본용.
BEGIN READ ONLY;
SET LOCAL max_parallel_workers_per_gather=0;
SET LOCAL jit=off;
WITH images AS (
    SELECT p.id, p.country, p.image_url,
           count(i.id) AS candidates,
           count(*) FILTER (WHERE i.status='BROKEN') AS broken,
           count(*) FILTER (WHERE i.status='OK' AND i.display_rank IS NOT NULL AND i.usage='SERVE'
                  AND i.license IS NOT NULL AND i.url LIKE 'https://%' AND i.url IS DISTINCT FROM p.image_url) AS extra,
           bool_or(i.url=p.image_url AND i.status IN ('BROKEN','ROBOTS','NOT_IMAGE','TOO_SMALL')) AS bad,
           count(*) FILTER (WHERE i.status='OK' AND i.usage='SERVE' AND i.width>=400 AND i.height>=160) AS measured
    FROM places p LEFT JOIN place_images i ON i.place_id=p.id
    WHERE p.active AND p.merged_into_id IS NULL AND p.country=:'country'
    GROUP BY p.id
)
SELECT country,count(*) AS active,count(image_url) AS covers,
       round(100.0*count(image_url)/count(*),2) AS cover_pct,
       count(image_url)-count(DISTINCT image_url) AS repeated_cover_urls,
       sum(candidates) AS candidates,sum(broken) AS broken,count(*) FILTER (WHERE bad) AS flagged_covers,
       sum(measured) AS measured_licensed,sum(extra) AS extras,
       round(avg(least(6,extra+(image_url IS NOT NULL)::int)),4) AS possible_photos_per_place,
       count(*) FILTER(WHERE extra+(image_url IS NOT NULL)::int>=3) AS three_or_more
FROM images GROUP BY country;

WITH usage AS (
    SELECT s.id,p.image_url,count(i.id) AS extra
    FROM itinerary_steps s JOIN places p ON p.id=s.place_id
    LEFT JOIN place_images i ON i.place_id=p.id AND i.status='OK' AND i.display_rank IS NOT NULL
        AND i.usage='SERVE' AND i.license IS NOT NULL AND i.url LIKE 'https://%' AND i.url IS DISTINCT FROM p.image_url
    WHERE p.country=:'country' GROUP BY s.id,p.image_url
)
SELECT count(*) AS linked_steps,count(image_url) AS covers,
       count(*) FILTER(WHERE extra>0) AS with_more,
       count(*) FILTER(WHERE image_url IS NOT NULL OR extra>0) AS possible_steps,
       sum(least(6,extra+(image_url IS NOT NULL)::int)) AS possible_photos
FROM usage;
ROLLBACK;
