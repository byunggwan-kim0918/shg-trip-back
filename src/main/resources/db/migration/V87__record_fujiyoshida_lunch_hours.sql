-- https://fujiyoshida.net/gourmet/index.php?p=99
-- 상호·원천 ID·전화번호가 일치하는 경우에만 점심 영업과 목요일 휴무를 채운다.
UPDATE places p
SET opening_hours = '월요일: 11:30 ~ 14:30, 화요일: 11:30 ~ 14:30, 수요일: 11:30 ~ 14:30, 목요일: 휴무, 금요일: 11:30 ~ 14:30, 토요일: 11:30 ~ 14:30, 일요일: 11:30 ~ 14:30',
    opening_hours_source = 'tourism'
FROM place_source_refs r
WHERE r.place_id = p.id AND r.source = 'overture' AND r.source_record_id = '752f414c-5e7a-4539-90d2-6081d832e7e2'
  AND p.country = 'JP' AND p.name = 'てんせいや' AND p.phone = '+81555239163'
  AND p.active AND p.merged_into_id IS NULL AND nullif(trim(p.opening_hours), '') IS NULL;
