-- 판정 규칙으로 거절한 연결의 사유와 규칙 판. 규칙이 바뀌면 그 판 이하에서 같은 사유로 거절한 연결만 골라 다시 판정한다.
ALTER TABLE place_web_sources ADD COLUMN reject_reason VARCHAR(64);
ALTER TABLE place_web_sources ADD COLUMN rules_version VARCHAR(16);

COMMENT ON COLUMN place_web_sources.reject_reason IS '판정 규칙 거절 사유(subject:<종류>:<낱말>). 일치 점수로 거절한 연결은 NULL.';
COMMENT ON COLUMN place_web_sources.rules_version IS 'reject_reason을 남긴 판정 규칙 판(revalidate.fingerprint).';

-- 공급자 원문을 읽는 쪽은 이 뷰를 쓴다. 정리 작업이 멈춰도 캐시 기한(Hot Pepper 24시간)이 지난 행은 보이지 않는다.
CREATE VIEW provider_records_fresh AS
SELECT * FROM provider_records
WHERE provider = 'hotpepper' AND fetched_at > now() - INTERVAL '24 hours';
