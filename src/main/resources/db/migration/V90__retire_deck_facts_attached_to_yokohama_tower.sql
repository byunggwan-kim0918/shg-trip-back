-- https://yokohama-landmark.jp/skygarden/
-- 69층 입장료와 종전 전망대 시간은 건물 방문 비용·영업시간으로 쓸 수 없다. 원래 가격 주장은 이력에 남긴다.
UPDATE place_fact_claims c SET superseded_at = CURRENT_TIMESTAMP
FROM places p
WHERE c.place_id = p.id AND p.country = 'JP' AND p.wikidata_id = 'Q587108' AND p.name = '横浜ランドマークタワー'
  AND c.field = 'admission_fee' AND c.source_kind = 'REFERENCE' AND c.source_ref = 'wikivoyage:en:Yokohama'
  AND c.value->>'currency' = 'JPY' AND c.value->>'amount' = '1000' AND c.superseded_at IS NULL;

UPDATE places SET opening_hours = NULL, opening_hours_source = NULL
WHERE country = 'JP' AND wikidata_id = 'Q587108' AND name = '横浜ランドマークタワー' AND active
  AND opening_hours_source = 'reference'
  AND opening_hours = '월요일: 10:00 ~ 21:00, 화요일: 10:00 ~ 21:00, 수요일: 10:00 ~ 21:00, 목요일: 10:00 ~ 21:00, 금요일: 10:00 ~ 21:00, 토요일: 10:00 ~ 22:00, 일요일: 10:00 ~ 21:00';

UPDATE places SET description = '미나토미라이의 랜드마크로 건물 외관을 볼 수 있고 저층에는 상점·식당이 있다. 69층 전망대 스카이가든은 공사로 휴업 중이며 2028년 이후 재개 예정이다. 점포별 영업시간을 확인해야 한다.'
WHERE country = 'JP' AND wikidata_id = 'Q587108' AND name = '横浜ランドマークタワー' AND active
  AND description LIKE '요코하마 미나토미라이 지구를 대표하는 초고층 빌딩으로, 상층부 전망대에서%';
