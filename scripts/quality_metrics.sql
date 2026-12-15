-- 일정 품질 측정 — 개선 전후 대조용 고정 지표
-- 사용: docker exec -i shg-trip-postgres psql -U weShg -d trip -v ids='92,93,94,95' < scripts/quality_metrics.sql
\set idlist :ids

\echo '=== 1) 일일 이동거리 (표시 km)'
SELECT itinerary_id AS id, day_number AS d, round(sum(transportation_distance)) AS km
FROM itinerary_steps WHERE itinerary_id IN (:idlist)
GROUP BY 1,2 ORDER BY 1,2;

\echo '=== 2) 일차별 이동 제외 대기 (이동 미상·시각 역전은 미확인, 분포는 누적)'
WITH ordered AS (
  SELECT itinerary_id, day_number, step_order, start_time::time AS st, transportation_duration AS travel,
    row_number() OVER w AS seq, lag(end_time::time) OVER w AS prev
  FROM itinerary_steps WHERE itinerary_id IN (:idlist)
  WINDOW w AS (PARTITION BY itinerary_id, day_number ORDER BY step_order)
), gaps AS (
  SELECT *, (EXTRACT(epoch FROM st - prev)/60)::int AS raw_gap,
    CASE WHEN travel >= 0 AND st >= prev THEN greatest(0, (EXTRACT(epoch FROM st - prev)/60)::int - travel) END AS idle
  FROM ordered
), daily AS (
  SELECT itinerary_id AS id, day_number AS d,
    count(*) FILTER (WHERE seq > 1 AND idle IS NULL) AS unknown_count,
    coalesce(sum(idle),0) AS known_minutes, count(*) FILTER (WHERE raw_gap >= 150) AS raw150,
    count(*) FILTER (WHERE idle >= 60) AS n60, count(*) FILTER (WHERE idle >= 90) AS n90,
    count(*) FILTER (WHERE idle >= 120) AS n120, count(*) FILTER (WHERE idle >= 150) AS n150,
    coalesce(sum(idle) FILTER (WHERE idle >= 150),0) AS long_minutes
  FROM gaps GROUP BY 1,2
)
SELECT * FROM daily
CROSS JOIN (SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY known_minutes) AS daily_median,
                   percentile_disc(0.95) WITHIN GROUP (ORDER BY known_minutes) AS daily_p95
            FROM daily WHERE unknown_count=0) summary
ORDER BY id, d;

\echo '=== 3) 하루 종료 시각'
SELECT itinerary_id AS id, day_number AS d, min(start_time) AS 시작, max(end_time) AS 종료
FROM itinerary_steps WHERE itinerary_id IN (:idlist) GROUP BY 1,2 ORDER BY 1,2;

\echo '=== 4) 구성비 (관광 : 식음료)'
WITH t AS (SELECT s.itinerary_id AS id,
  CASE WHEN p.category LIKE 'Dining%' THEN '식음료'
       WHEN p.category LIKE '%Lodging%' THEN '숙박'
       WHEN p.category LIKE '%Transport%' THEN '교통'
       ELSE '관광' END AS kind
  FROM itinerary_steps s JOIN places p ON p.id=s.place_id WHERE s.itinerary_id IN (:idlist))
SELECT id, count(*) FILTER (WHERE kind='관광') AS 관광,
       count(*) FILTER (WHERE kind='식음료') AS 식음료,
       count(*) FILTER (WHERE kind='숙박') AS 숙박, count(*) FILTER (WHERE kind='교통') AS 교통
FROM t GROUP BY 1 ORDER BY 1;

\echo '=== 5) 동일 cuisine 반복 (돼지고기 기준)'
SELECT s.itinerary_id AS id,
  count(*) FILTER (WHERE p.name ~ '(흑돼지|오겹|두루치기|고기|갈비|돼지)') AS 돼지고기,
  count(*) FILTER (WHERE p.category LIKE 'Dining%') AS 식음료전체
FROM itinerary_steps s JOIN places p ON p.id=s.place_id
WHERE s.itinerary_id IN (:idlist) GROUP BY 1 ORDER BY 1;

\echo '=== 6) 식사 간격 (180분 미만만)'
WITH m AS (SELECT s.itinerary_id AS id, s.day_number AS d, s.start_time::time AS st,
  s.end_time::time AS et, p.name
  FROM itinerary_steps s JOIN places p ON p.id=s.place_id
  WHERE s.itinerary_id IN (:idlist) AND p.category LIKE 'Dining%')
SELECT id, d, left(name,16) AS 앞,
  (EXTRACT(epoch FROM lead(st) OVER (PARTITION BY id,d ORDER BY st) - et)/60)::int AS 간격분,
  left(lead(name) OVER (PARTITION BY id,d ORDER BY st),16) AS 뒤
FROM m ORDER BY 4 NULLS LAST;

\echo '=== 7) 메인 스텝의 집합 POI / 행정구역'
SELECT s.itinerary_id AS id, left(p.name,30) AS 장소
FROM itinerary_steps s JOIN places p ON p.id=s.place_id
WHERE s.itinerary_id IN (:idlist)
  AND (p.name ~ '(특구|관광지구|관광권역|지질공원)' OR length(trim(p.address)) < 12);

\echo '=== 8) 숙소 연속성'
SELECT s.itinerary_id AS id, count(DISTINCT p.name) AS 숙소종류,
       string_agg(DISTINCT left(p.name,14), ', ') AS 숙소
FROM itinerary_steps s JOIN places p ON p.id=s.place_id
WHERE s.itinerary_id IN (:idlist) AND p.category LIKE '%Lodging%' GROUP BY 1 ORDER BY 1;
