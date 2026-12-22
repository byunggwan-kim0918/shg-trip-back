SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '25s';

CREATE TABLE generation_jobs (
    job_id uuid PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    guest boolean NOT NULL,
    request_key varchar(64),
    fingerprint varchar(64) NOT NULL,
    state varchar(12) NOT NULL CHECK (state IN ('PENDING','RUNNING','DONE','FAILED','CANCELLED','EXPIRED')),
    started_at timestamptz,
    deadline timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    itinerary_id bigint UNIQUE REFERENCES itineraries(id) ON DELETE SET NULL,
    settled boolean NOT NULL DEFAULT false,
    CHECK (itinerary_id IS NULL OR state = 'DONE'),
    UNIQUE (user_id, request_key)
);
CREATE UNIQUE INDEX uq_generation_live ON generation_jobs(user_id, state)
    WHERE state IN ('RUNNING','PENDING');
CREATE INDEX ix_generation_deadline ON generation_jobs(deadline) WHERE state IN ('RUNNING','PENDING');
CREATE INDEX ix_generation_repair ON generation_jobs(created_at)
    WHERE NOT settled AND state NOT IN ('RUNNING','PENDING');
CREATE INDEX ix_generation_retention ON generation_jobs(created_at);

-- 생성 기록과 일정을 지워도 비회원 무료 횟수가 돌아오지 않는다.
CREATE TABLE generation_guest_usage (
    user_id bigint PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    used integer NOT NULL CHECK (used >= 0)
);
