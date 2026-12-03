INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence, observed_at)
SELECT p.id, 'admission_fee', '{"amount":500,"currency":"JPY"}'::jsonb,
       'OFFICIAL', 'https://www.town.yakushima.kagoshima.jp/kanko/English/2/3/2433.html', 'dataset',
       'Published rate per person for high school students and older.',
       '2026-12-01T00:00:00+09:00'
FROM places p JOIN place_source_refs r ON r.place_id = p.id
WHERE p.active AND p.merged_into_id IS NULL AND p.country = 'JP'
  AND p.wikidata_id = 'Q127698135' AND r.source = 'overture'
  AND r.source_record_id = 'a67990a7-ebda-48dc-8b5a-c0b23c58fb1d'
ON CONFLICT (place_id, field, source_ref, method) DO NOTHING;
