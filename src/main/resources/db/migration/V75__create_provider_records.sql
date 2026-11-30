-- 외부 API가 돌려준 업체 정보 원문. 약관상 오래 보관하거나 가공할 수 없는 공급자(Hot Pepper 등)의 값은 places·place_fact_claims에
-- 옮기지 않고 여기에 받은 그대로 두며, 공급자 캐시 기한(fetched_at 기준)이 지난 행은 수집 주기가 지운다.
CREATE TABLE provider_records (
    provider      VARCHAR(32)  NOT NULL,
    record_id     VARCHAR(64)  NOT NULL,
    place_id      BIGINT       REFERENCES places (id),
    match_basis   VARCHAR(32),
    match_meters  INTEGER,
    payload       JSONB        NOT NULL,
    fetched_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (provider, record_id)
);

CREATE INDEX idx_provider_records_place ON provider_records (place_id);
CREATE INDEX idx_provider_records_fetched ON provider_records (provider, fetched_at);

COMMENT ON COLUMN provider_records.payload IS '공급자 응답의 업체 한 건(필드 이름·값 그대로).';
COMMENT ON COLUMN provider_records.fetched_at IS '마지막으로 받은 시각. 공급자 캐시 기한(countries 설정 cache_hours)이 지나면 행을 지운다.';
