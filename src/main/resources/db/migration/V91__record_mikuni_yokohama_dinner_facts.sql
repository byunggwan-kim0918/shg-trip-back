-- https://www.mikuni-yokohama.com/information/index.html
UPDATE places p
SET opening_hours = h.hours, opening_hours_source = 'site'
FROM place_source_refs r
CROSS JOIN LATERAL (
    SELECT string_agg(day || ': 11:30 ~ 15:00, 17:30 ~ 22:00', ', ' ORDER BY n) AS hours
    FROM unnest(ARRAY['월요일','화요일','수요일','목요일','금요일','토요일','일요일']) WITH ORDINALITY d(day,n)
) h
WHERE r.place_id = p.id AND r.source = 'overture' AND r.source_record_id = 'e156ecea-eddd-485b-ae12-3b721895d8f7'
  AND p.country = 'JP' AND p.region = 'Yokohama' AND p.name = 'ミクニ ヨコハマ' AND p.phone = '+81454420430'
  AND p.active AND p.merged_into_id IS NULL AND nullif(trim(p.opening_hours), '') IS NULL;

-- 정규 저녁 코스의 공시 가격이다. 선택 추가 메뉴·서비스료와 여행일 환율은 별도다.
INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence, observed_at)
SELECT p.id, 'price_range', '{"min":9000,"max":16000,"currency":"JPY"}'::jsonb,
       'OFFICIAL', 'https://www.mikuni-yokohama.com/topics/dinner', 'dataset',
       '저녁 코스 9,000~16,000엔. 음료·선택 추가 메뉴를 포함하지 않은 공개 가격.',
       '2026-12-01T17:44:00+09:00'
FROM places p JOIN place_source_refs r ON r.place_id = p.id
WHERE r.source = 'overture' AND r.source_record_id = 'e156ecea-eddd-485b-ae12-3b721895d8f7'
  AND p.country = 'JP' AND p.region = 'Yokohama' AND p.name = 'ミクニ ヨコハマ' AND p.phone = '+81454420430'
  AND p.active AND p.merged_into_id IS NULL
ON CONFLICT (place_id, field, source_ref, method) DO NOTHING;
