-- 주간 서문시장에 연결된 야시장 시간만 교정한다. 관광공사 안내는 점포별 차이와 첫째·셋째 일요일 휴무를 명시한다.
-- https://access.visitkorea.or.kr/ms/detail.do?cotId=9b79d379-def2-455d-a50d-95562aa702e9
UPDATE places
SET opening_hours = '월요일: 09:00 ~ 18:00, 화요일: 09:00 ~ 18:00, 수요일: 09:00 ~ 18:00, 목요일: 09:00 ~ 18:00, 금요일: 09:00 ~ 18:00, 토요일: 09:00 ~ 18:00, 일요일: 09:00 ~ 18:00 (매월 1·3주 휴무)',
    opening_hours_source = 'tourism'
WHERE country = 'KR' AND region = 'Daegu' AND name = '서문시장'
  AND fsq_place_id = '4b7e200bf964a520a8e32fe3' AND tourapi_content_id = '132532'
  AND active AND merged_into_id IS NULL AND opening_hours_source = 'site'
  AND opening_hours = '월요일: 휴무, 화요일: 휴무, 수요일: 휴무, 목요일: 휴무, 금요일: 19:00 ~ 23:30, 토요일: 19:00 ~ 23:30, 일요일: 19:00 ~ 22:30';
