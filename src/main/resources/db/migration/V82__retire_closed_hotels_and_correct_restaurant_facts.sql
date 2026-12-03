-- Closure sources and field observations are recorded in docs/phase5-place-data-defects.md.
-- Match the original building, keeping existing itineraries and references intact.
UPDATE places p
SET active = false, deactivated_at = now(), deactivated_reason = 'policy', updated_at = now()
FROM place_source_refs r
WHERE r.place_id = p.id AND r.source = 'overture' AND p.country = 'JP' AND p.place_role = 'LODGING'
  AND p.active AND p.merged_into_id IS NULL
  AND (p.wikidata_id, r.source_record_id) IN (
      ('Q11355144', 'ebcfa69b-e0c2-47db-8783-f9163bf81dc4'),
      ('Q11350929', 'c8f2181d-b22d-44a4-9e55-2c04bf86d0b6')
  );

-- The restaurant confirms Ishigaki beef steak. Its price remains unknown.
INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence, observed_at)
SELECT r.place_id, 'menu', '{"items":[{"name":"石垣牛のステーキ"}],"partial":true}'::jsonb,
       'OFFICIAL', 'https://ishigaki-takana.com/about.html', 'dataset',
       'Operator identifies the steak as a house specialty. Address and telephone match the restaurant.',
       '2026-12-01T00:00:00+09:00'
FROM place_source_refs r JOIN places p ON p.id = r.place_id
WHERE r.source = 'overture' AND r.source_record_id = '2ef6e639-d469-4dd4-94df-9151ac243820'
  AND p.country = 'JP' AND p.name = '担たん亭' AND p.phone = '+81980822190'
ON CONFLICT (place_id, field, source_ref, method) DO NOTHING;

-- 13:30 is last order at lunch. Dinner is a separate service from 17:30 to last order at 20:00.
UPDATE place_fact_claims c SET superseded_at = now()
FROM place_source_refs r
WHERE c.place_id = r.place_id AND r.source = 'overture'
  AND r.source_record_id = '2ef6e639-d469-4dd4-94df-9151ac243820'
  AND c.source_ref = 'https://ishigaki-takana.com/about.html' AND c.field = 'last_entry'
  AND c.value = '{"minute":810}'::jsonb AND c.superseded_at IS NULL;
