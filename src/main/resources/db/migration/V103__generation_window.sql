SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '25s';

-- 전환 승인과 요청 권한은 별개다. 전환 전에는 새 생성 권한을 발급하지 않는다.
CREATE TABLE generation_window (
    singleton boolean PRIMARY KEY CHECK (singleton),
    epoch uuid NOT NULL,
    mode text NOT NULL CHECK (mode IN ('CLOSED', 'CHAT', 'OPEN'))
);
INSERT INTO generation_window VALUES (true, gen_random_uuid(), 'CLOSED');

ALTER TABLE generation_jobs ADD COLUMN write_epoch uuid;
CREATE TABLE generation_permits (
    user_id bigint PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    request_key varchar(64) NOT NULL UNIQUE,
    fingerprint varchar(64) NOT NULL,
    epoch uuid NOT NULL,
    expires_at timestamptz NOT NULL
);
CREATE INDEX ix_generation_permit_expiry ON generation_permits(expires_at);

-- 새 비회원만 0회임을 증명할 수 있다. 이전 계정의 누락은 자동 초기화하지 않는다.
CREATE FUNCTION generation_init_guest() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO public.generation_guest_usage(user_id, used) VALUES (NEW.id, 0);
    RETURN NEW;
END $$;
CREATE TRIGGER generation_init_guest AFTER INSERT ON users
    FOR EACH ROW WHEN (NEW.role = 'GUEST') EXECUTE FUNCTION generation_init_guest();

-- 원장과 일정이 같은 트랜잭션에서 확정돼야 한다. 이전 실행기의 INSERT도 커밋할 수 없다.
CREATE FUNCTION generation_require_commit() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    active_epoch uuid;
    active_mode text;
BEGIN
    SELECT epoch, mode INTO active_epoch, active_mode
      FROM public.generation_window WHERE singleton FOR SHARE;
    IF active_epoch IS NULL OR active_mode = 'CLOSED' OR NOT EXISTS (
        SELECT 1 FROM public.generation_jobs j JOIN public.users u ON u.id=j.user_id
        WHERE j.itinerary_id=NEW.id AND j.state='DONE' AND j.write_epoch=active_epoch
          AND (active_mode='OPEN' OR j.request_key IS NULL)
          AND (j.user_id=NEW.user_id OR (j.guest AND u.merged_into_user_id=NEW.user_id))
    ) THEN
        RAISE EXCEPTION 'unverified generation commit' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END $$;

CREATE FUNCTION generation_require_writer() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM public.generation_jobs j
        JOIN public.users u ON u.id=j.user_id
        JOIN public.generation_window w ON w.singleton AND w.epoch=j.write_epoch
        WHERE j.job_id=nullif(current_setting('shg.generation_job',true),'')::uuid
          AND (w.mode='OPEN' OR (w.mode='CHAT' AND j.request_key IS NULL))
          AND j.state='RUNNING' AND j.started_at IS NOT NULL AND j.deadline>clock_timestamp()
          AND (j.user_id=NEW.user_id OR (j.guest AND u.merged_into_user_id=NEW.user_id))
        FOR SHARE OF w
    ) THEN
        RAISE EXCEPTION 'generation writer unavailable' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
