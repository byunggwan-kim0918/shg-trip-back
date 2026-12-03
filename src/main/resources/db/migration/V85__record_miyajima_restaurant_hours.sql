-- https://www.miyajima.or.jp/sp/shoplist_ca01.php
-- 관광협회의 상호·전화번호와 일치하는 식당에만 적용한다. 이미 조사된 영업시간은 보존한다.
UPDATE places p
SET opening_hours = '월요일: 10:00 ~ 18:00, 화요일: 10:00 ~ 18:00, 수요일: 휴무, 목요일: 10:00 ~ 18:00, 금요일: 10:00 ~ 18:00, 토요일: 10:00 ~ 18:00, 일요일: 10:00 ~ 18:00',
    opening_hours_source = 'tourism'
FROM place_source_refs r
WHERE r.place_id = p.id AND r.source = 'overture' AND r.source_record_id = '68623d42-e197-4951-bbe6-4834affe42fd'
  AND p.active AND p.merged_into_id IS NULL AND p.country = 'JP'
  AND p.name = '中屋玉仙堂' AND p.phone = '+81829442870' AND nullif(trim(p.opening_hours), '') IS NULL;
