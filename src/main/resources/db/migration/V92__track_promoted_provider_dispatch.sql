ALTER TABLE place_enrich_requests ADD COLUMN provider_stage varchar(16)
    CHECK (provider_stage IN ('enrichment', 'answered', 'embedding')),
    ADD COLUMN response_json text,
    ADD COLUMN response_input_fp varchar(16);

COMMENT ON COLUMN place_enrich_requests.provider_stage IS
    '호출 전에 기록한다. 작업자가 종료돼도 공급자 처리 여부를 대조할 때까지 새 호출을 막는다.';
