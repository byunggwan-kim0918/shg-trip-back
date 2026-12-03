-- 일본어·한국어 영업 공지가 모두 휴원을 예고한 기간. 매년 되풀이되는 휴무가 아니다.
INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence, observed_at)
SELECT r.place_id, 'closure_period', '{"from":"2027-01-23","through":"2027-02-12"}'::jsonb,
       'OFFICIAL', 'https://www.kobeherb.com/kr/hours-of-operation-and-fares/', 'dataset',
       '로프웨이 정기 점검 기간에 허브원과 로프웨이가 함께 휴원', '2026-12-01T13:00:00+09:00'
FROM place_source_refs r JOIN places p ON p.id = r.place_id
WHERE p.country = 'JP' AND p.region = 'Kobe' AND p.merged_into_id IS NULL
  AND (r.source, r.source_record_id) IN (('overture', 'bb246fc8-f6ba-495c-86c3-621286a36edf'),
                                          ('fsq', '5deecdcadf2c9e00087c42cc'))
ON CONFLICT (place_id, field, source_ref, method) DO NOTHING;
