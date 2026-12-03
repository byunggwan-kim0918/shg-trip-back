INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence, observed_at)
SELECT p.id, 'admission_fee', '{"amount":37900,"currency":"KRW"}'::jsonb,
       'OFFICIAL', 'https://m.aquaplanet.co.kr/yeosu/guide/schedule/charge.do', 'dataset',
       'Published standard adult ticket. Senior and other discounts depend on eligibility.',
       '2026-12-01T00:00:00+09:00'
FROM places p
WHERE p.active AND p.merged_into_id IS NULL AND p.country = 'KR'
  AND p.name = '아쿠아플라넷 여수'
  AND p.latitude BETWEEN 34.744 AND 34.749 AND p.longitude BETWEEN 127.746 AND 127.752
ON CONFLICT (place_id, field, source_ref, method) DO NOTHING;
