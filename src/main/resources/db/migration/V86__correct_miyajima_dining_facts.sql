-- https://miyajima-mametanuki.com/contents.html
-- 같은 지점의 두 원천 행에 남은 연속 영업시간을 점심·저녁 두 구간으로 수정한다.
WITH hours AS (
    SELECT string_agg(day || ': 11:00 ~ 15:00, 17:00 ~ 20:30', ', ' ORDER BY n) AS current_hours,
           string_agg(day || ': 10:00 ~ 19:00', ', ' ORDER BY n) AS old_hours
    FROM unnest(ARRAY['월요일','화요일','수요일','목요일','금요일','토요일','일요일']) WITH ORDINALITY d(day,n)
)
UPDATE places p SET opening_hours = h.current_hours, opening_hours_source = 'site'
FROM hours h, place_source_refs r
WHERE r.place_id = p.id AND r.source = 'overture'
  AND r.source_record_id IN ('8d091af9-f0cb-4a75-92be-687024b7d083','ec19d627-6ba0-4efd-a846-1cb5cf17e40a')
  AND p.country = 'JP' AND p.phone = '+81-829-44-2152'
  AND p.opening_hours = h.old_hours AND p.active AND p.merged_into_id IS NULL;

-- https://www.miyajima.or.jp/member/sweets.html
UPDATE places p SET place_role = 'CAFE'
FROM place_source_refs r
WHERE r.place_id = p.id AND r.source = 'fsq' AND r.source_record_id = '505d5ac5e4b06ee0cbeaec31'
  AND p.country = 'JP' AND p.phone = '0829-44-0211' AND p.category LIKE '%> Wagashi Place'
  AND p.place_role = 'MEAL' AND p.active AND p.merged_into_id IS NULL;
