-- https://www.okinawastory.jp/spot/20400902
-- https://jmapcode.com/mapcode/tamatorizaki-observatory
UPDATE places
SET latitude = 24.490540,
    longitude = 124.278909,
    region = 'Ishigaki',
    name_ko = '다마토리자키 전망대',
    description = NULL
WHERE country = 'JP'
  AND fsq_place_id = '504c291fe4b08bf9ea217b84'
  AND name = '玉取崎展望台'
  AND region = 'Okinawa'
  AND latitude BETWEEN 26.29 AND 26.30
  AND longitude BETWEEN 127.79 AND 127.80;
