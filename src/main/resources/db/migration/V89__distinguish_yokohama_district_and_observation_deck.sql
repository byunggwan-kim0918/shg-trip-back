-- https://www.welcome.city.yokohama.jp/spot/details.php?bbid=815
UPDATE places p SET category = 'Landmarks and Outdoors > Neighborhood', place_role = 'SIGHT'
FROM place_source_refs r
WHERE r.place_id = p.id AND r.source = 'overture' AND r.source_record_id = '97f1b440-750f-4ddd-8814-31b9e9ef8942'
  AND p.country = 'JP' AND p.region = 'Yokohama' AND p.name = '横浜中華街' AND p.place_role = 'MEAL'
  AND p.category = 'Dining and Drinking > Restaurant > Asian Restaurant > Chinese Restaurant'
  AND p.active AND p.merged_into_id IS NULL;

-- 공식 공지의 휴업 범위는 건물 전체가 아닌 69층 전망대다. 시설의 독립된 이름·공식 URL로 식별한다.
INSERT INTO places (name, name_ko, country, region, address, latitude, longitude, category, place_role, source, website_url, description)
SELECT '横浜ランドマークタワー スカイガーデン', '요코하마 랜드마크 타워 스카이가든', b.country, b.region,
       b.address || ' 69F', b.latitude, b.longitude, 'Landmarks and Outdoors > Scenic Lookout', 'SIGHT',
       'official', 'https://yokohama-landmark.jp/skygarden/', '69층 전망대. 대규모 공사로 휴업 중이며 2028년 이후 재개 예정, 정확한 재개일 미정.'
FROM places b JOIN place_source_refs r ON r.place_id = b.id
WHERE r.source = 'overture' AND r.source_record_id = 'd4110bf3-d85b-4556-a026-b19c77942688'
  AND b.wikidata_id = 'Q587108' AND b.country = 'JP' AND b.active AND b.merged_into_id IS NULL
  AND NOT EXISTS (SELECT 1 FROM places p WHERE p.country = b.country AND p.region = b.region AND p.active
       AND (p.website_url = 'https://yokohama-landmark.jp/skygarden/' OR p.name = '横浜ランドマークタワー スカイガーデン'));

INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence, observed_at)
SELECT p.id, 'closure_period', '{"from":"2026-01-01","through":"2027-12-31"}'::jsonb,
       'OFFICIAL', 'https://yokohama-landmark.jp/skygarden/', 'dataset',
       '2025년 12월 31일 마지막 영업. 공사 후 재개는 2028년 이후로 공지되어, 적어도 2027년 말까지 휴업.',
       '2026-12-01T17:00:00+09:00'
FROM places p WHERE p.country = 'JP' AND p.region = 'Yokohama' AND p.active AND p.merged_into_id IS NULL
  AND p.name = '横浜ランドマークタワー スカイガーデン' AND p.website_url = 'https://yokohama-landmark.jp/skygarden/'
ON CONFLICT (place_id, field, source_ref, method) DO NOTHING;
