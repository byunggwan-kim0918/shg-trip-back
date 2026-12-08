-- 국가 카탈로그 핀과 같은 트랜잭션에서 물리 교체의 복구 범위를 기록한다.
ALTER TABLE place_catalog_releases ADD COLUMN physical_receipt jsonb;
