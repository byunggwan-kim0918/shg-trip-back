SET LOCAL lock_timeout = '5s';

ALTER TABLE users
    DROP CONSTRAINT chk_users_role,
    ADD CONSTRAINT chk_users_role CHECK (role IN ('USER', 'ADMIN', 'GUEST')),
    ADD COLUMN merged_into_user_id BIGINT,
    ADD COLUMN last_active_at      TIMESTAMPTZ;

CREATE INDEX idx_users_guest_last_active ON users (last_active_at)
    WHERE role = 'GUEST' AND merged_into_user_id IS NULL AND status = 'ACTIVE';

COMMENT ON COLUMN users.merged_into_user_id IS '비회원(GUEST)이 로그인해 일정·대화를 옮긴 회원 id. 채워지면 이 비회원 토큰은 더 쓰지 않는다.';
COMMENT ON COLUMN users.last_active_at IS '비회원의 마지막 활동(발급·토큰 갱신·생성). 보존 기간이 지나면 GuestPurgeJob이 일정을 지운다.';
