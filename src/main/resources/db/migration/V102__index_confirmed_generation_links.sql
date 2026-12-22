SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '25s';

-- 회원 전환은 상담 소유자만 바꾸므로 작업 UUID로 연결을 찾는다.
CREATE INDEX ix_chat_confirmed_generation ON trip_chat_sessions(job_id, expires_at)
    WHERE status = 'CONFIRMED';

-- 비회원으로 시작한 직접 요청의 키만 조회한다. 무키 상담에는 추가 인덱스 행이 없다.
CREATE INDEX ix_guest_generation_retry ON generation_jobs(request_key, user_id)
    WHERE guest AND request_key IS NOT NULL;
