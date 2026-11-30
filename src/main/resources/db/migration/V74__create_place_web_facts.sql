-- 장소 웹 정보 수집(place-pipeline/pipeline/web)과 그 결과의 반영. 같은 주소는 여러 장소가 가리켜도 한 번만 받는다.
-- places 열 추가는 짧은 배타 잠금이 필요하다. 긴 배치 쿼리 뒤에서 기다리며 읽기를 막지 않도록 기다림에 상한을 둔다.
SET LOCAL lock_timeout = '5s';
CREATE TABLE web_pages (
    id            BIGSERIAL    PRIMARY KEY,
    url           TEXT         NOT NULL UNIQUE,
    host          VARCHAR(255) NOT NULL,
    status        VARCHAR(16)  NOT NULL DEFAULT 'NEW',
    http_status   SMALLINT,
    final_url     TEXT,
    etag          TEXT,
    last_modified TEXT,
    content_hash  CHAR(64),
    content_type  VARCHAR(100),
    rendered      BOOLEAN      NOT NULL DEFAULT false,
    title         TEXT,
    text_excerpt  TEXT,
    structured    JSONB,
    fetched_at    TIMESTAMPTZ,
    changed_at    TIMESTAMPTZ,
    next_fetch_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    fail_count    SMALLINT     NOT NULL DEFAULT 0,
    last_error    VARCHAR(300),
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX idx_web_pages_due ON web_pages (next_fetch_at);
CREATE INDEX idx_web_pages_host ON web_pages (host);

COMMENT ON COLUMN web_pages.status IS 'NEW·OK·ROBOTS·HTTP_ERROR·NOT_HTML·TOO_LARGE·BLOCKED_HOST·FAILED. 실패해도 이전 내용·추출 결과는 지우지 않는다.';
COMMENT ON COLUMN web_pages.text_excerpt IS '영업시간·요금·휴무가 적힌 부분을 앞에 둔 본문 발췌. Haiku 추출의 입력이고 근거 인용을 이 글에서 확인한다.';
COMMENT ON COLUMN web_pages.structured IS 'JSON-LD·Open Graph·meta에서 읽은 값(코드 파싱 결과).';

-- 장소 ↔ 그 장소를 설명하는 페이지. 공식 홈페이지·관광기관·안내 사이트·위키를 가르고 어디서 찾았는지 남긴다.
CREATE TABLE place_web_sources (
    place_id      BIGINT       NOT NULL REFERENCES places (id),
    page_id       BIGINT       NOT NULL REFERENCES web_pages (id),
    kind          VARCHAR(16)  NOT NULL,
    discovered_by VARCHAR(32)  NOT NULL,
    match_score   REAL,
    status        VARCHAR(16)  NOT NULL DEFAULT 'CANDIDATE',
    first_seen_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_seen_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (place_id, page_id)
);

CREATE INDEX idx_place_web_sources_page ON place_web_sources (page_id);

COMMENT ON COLUMN place_web_sources.kind IS 'OFFICIAL(장소 자체 사이트)·TOURISM(관광기관·지자체)·LISTING(예약·안내 플랫폼)·WIKI·SNS·OTHER.';
COMMENT ON COLUMN place_web_sources.status IS 'CANDIDATE(발견)·CONFIRMED(페이지가 이 장소를 다룸)·REJECTED(다른 장소·관계없는 페이지).';

-- 장소마다 주소 찾기·검색을 언제 했는지. 검색 결과는 web_search_results에 두어 같은 질의를 다시 보내지 않는다.
CREATE TABLE place_web_status (
    place_id        BIGINT      PRIMARY KEY REFERENCES places (id),
    state           VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    missing         TEXT[],
    attempts        SMALLINT    NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_reason     VARCHAR(40),
    discovered_at   TIMESTAMPTZ,
    searched_at     TIMESTAMPTZ,
    search_provider VARCHAR(16),
    last_result     VARCHAR(32),
    extracted_at    TIMESTAMPTZ,
    applied_at      TIMESTAMPTZ,
    phone_lookup_at TIMESTAMPTZ,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_place_web_status_due ON place_web_status (next_attempt_at);
COMMENT ON COLUMN place_web_status.state IS 'PENDING(처음)·CHANGED(원천·이름 변경)·URL_FOUND(받을 페이지 남음)·NEEDS_MORE(빠진 사실 남음)·COMPLETE·TEMP_FAILED(일시 실패)·QUOTA_WAIT(검색 한도·공급자 없음). 수집 주기(pipeline.cycle)가 next_attempt_at이 지난 장소를 우선순위 순으로 맡는다.';
COMMENT ON COLUMN place_web_status.missing IS '아직 못 얻은 사실(opening_hours·menu·admission_fee·image). 다음 수집은 이 필드만 다시 찾는다.';
COMMENT ON COLUMN place_web_status.next_attempt_at IS '다음에 맡을 시각. 장소 처리를 마친 뒤에만 미룬다(도중에 멈추면 다음 실행이 다시 맡는다).';
COMMENT ON COLUMN place_web_status.applied_at IS '수집 사실을 places에 반영(PlaceWebFactJob)한 시각. extracted_at보다 앞서면 반영 대기다.';
COMMENT ON COLUMN place_web_status.phone_lookup_at IS '전화번호 공개 API(카카오 로컬 등)에 마지막으로 물은 시각. 못 찾은 장소를 매일 다시 묻지 않는다.';

-- 나라별 수집 주기(pipeline.cycle)도 배치 실행 이력(batch_runs)에 stage 'cycle:<작업>'으로 남긴다. 작업마다 주기가 지났는지,
-- 실패·중단 뒤 다시 돌지를 이 기록으로 정한다. 배치 jar 단계 행은 country가 비어 있다.
ALTER TABLE batch_runs
    ADD COLUMN country VARCHAR(2),
    ADD COLUMN stats   JSONB,
    DROP CONSTRAINT batch_runs_status_check,
    ADD CONSTRAINT batch_runs_status_check CHECK (status IN ('RUNNING', 'SUCCESS', 'FAILED', 'SKIPPED'));

CREATE INDEX idx_batch_runs_country_stage ON batch_runs (country, stage, started_at DESC) WHERE country IS NOT NULL;
COMMENT ON COLUMN batch_runs.country IS '수집 주기 작업의 나라. 배치 jar 단계 행은 비어 있다.';
COMMENT ON COLUMN batch_runs.stats IS '수집 주기 작업 결과 수치(대상·검색·페이지·사실·반영·토큰)와 summary 행의 실행 전후 확보율.';

CREATE TABLE web_search_results (
    provider    VARCHAR(16) NOT NULL,
    query       TEXT        NOT NULL,
    status      VARCHAR(16) NOT NULL,
    results     JSONB,
    searched_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (provider, query)
);

-- 출처마다 따로 남기는 장소 사실. 반영(PlaceWebFactJob)이 필드마다 확인 수준이 가장 높은 최신 값을 places에 쓴다.
CREATE TABLE place_fact_claims (
    id            BIGSERIAL    PRIMARY KEY,
    place_id      BIGINT       NOT NULL REFERENCES places (id),
    field         VARCHAR(32)  NOT NULL,
    value         JSONB        NOT NULL,
    source_kind   VARCHAR(16)  NOT NULL,
    source_ref    TEXT         NOT NULL,
    method        VARCHAR(16)  NOT NULL,
    evidence      TEXT,
    observed_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    superseded_at TIMESTAMPTZ,
    UNIQUE (place_id, field, source_ref, method)
);

CREATE INDEX idx_place_fact_claims_place ON place_fact_claims (place_id) WHERE superseded_at IS NULL;

COMMENT ON COLUMN place_fact_claims.field IS 'opening_hours·closed_days·last_entry·admission_fee·price_range·reservation·phone·website·menu·parking·description·listing_status.';
COMMENT ON COLUMN place_fact_claims.source_kind IS 'OFFICIAL(장소 공식 사이트·공공 원문)·TOURISM(관광기관)·REFERENCE(참고 사이트·OSM 같은 공개 정보, 한 곳이어도 최신이면 쓴다)·LISTING(안내 플랫폼)·OPEN_DATA(공개 데이터셋)·MODEL(추정).';
COMMENT ON COLUMN place_fact_claims.method IS 'json_ld·text_rule·meta·dataset. 웹 페이지 값은 코드 규칙으로만 읽는다.';
COMMENT ON COLUMN place_fact_claims.superseded_at IS '같은 출처의 다음 관측이 다른 값을 냈거나 출처 페이지가 다른 장소로 판정된 시각.';

-- 장소 사진 후보. 쓸 수 있는 방식(usage)이 SERVE인 것만 대표 사진이 된다.
CREATE TABLE place_images (
    id           BIGSERIAL    PRIMARY KEY,
    place_id     BIGINT       NOT NULL REFERENCES places (id),
    url          TEXT         NOT NULL,
    source       VARCHAR(16)  NOT NULL,
    page_url     TEXT,
    usage        VARCHAR(12)  NOT NULL,
    license      VARCHAR(64),
    credit       TEXT,
    width        INTEGER,
    height       INTEGER,
    bytes        INTEGER,
    content_type VARCHAR(60),
    match_basis  VARCHAR(24)  NOT NULL,
    score        REAL,
    status       VARCHAR(12)  NOT NULL DEFAULT 'UNCHECKED',
    checked_at   TIMESTAMPTZ,
    display_rank SMALLINT,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (place_id, url)
);

CREATE INDEX idx_place_images_place ON place_images (place_id);

COMMENT ON COLUMN place_images.usage IS 'SERVE(공개 라이선스·공공 이용 허락, 주소를 그대로 보여 준다)·PREVIEW(확인된 공식·관광기관 페이지가 공유용으로 내건 대표 이미지, 사이트 이름을 출처로 보여 준다)·CANDIDATE(이용 조건 미확인, 보여 주지 않는다).';
COMMENT ON COLUMN place_images.match_basis IS '장소와 같다고 본 근거: wikidata_p18·commons_geo·tourapi·jsonld_official·og_official·img_alt.';
COMMENT ON COLUMN place_images.status IS 'UNCHECKED·OK·BROKEN·TOO_SMALL·NOT_IMAGE.';
COMMENT ON COLUMN place_images.display_rank IS '장소 상세에 보여 줄 순서(1부터). PlaceWebFactJob이 정하고 null이면 보여 주지 않는다.';

ALTER TABLE places
    ADD COLUMN website_url          TEXT,
    ADD COLUMN phone                VARCHAR(40),
    ADD COLUMN admission_fee_source VARCHAR(10);

COMMENT ON COLUMN places.website_url IS '공식 홈페이지. place_fact_claims의 website와 확인된 공식 페이지를 반영한다.';
COMMENT ON COLUMN places.admission_fee_source IS '입장료를 확인한 출처(site·tourism·listing). 비어 있으면 관광공사 원문이나 보강 모델 추정이다.';
COMMENT ON COLUMN places.opening_hours_source IS 'official(관광공사 원문)·site(장소 공식 사이트)·tourism(관광기관 페이지)·listing(안내 사이트). 비어 있으면 출처 미상이다.';

-- 외부 API 일일 사용량. 공급처 한도가 하루 단위라 실행이 나뉘어도 같은 날 합계로 센다(TourAPI 일 10만 건 등).
CREATE TABLE api_call_usage (
    provider     VARCHAR(48) NOT NULL,
    day          DATE        NOT NULL,
    calls        INTEGER     NOT NULL DEFAULT 0,
    ok_calls     INTEGER     NOT NULL DEFAULT 0,
    failed_calls INTEGER     NOT NULL DEFAULT 0,
    exhausted_at TIMESTAMPTZ,
    PRIMARY KEY (provider, day)
);

COMMENT ON COLUMN api_call_usage.calls IS '그날 실제로 보낸 요청 수(재시도 포함).';
COMMENT ON COLUMN api_call_usage.exhausted_at IS '공급처가 한도 초과를 알린 시각. 있으면 그날은 그 기능을 더 부르지 않는다.';

-- 이어서 도는 작업의 진행 지점(TourAPI 변경 목록 수정일 등).
CREATE TABLE batch_cursors (
    name       VARCHAR(64) PRIMARY KEY,
    value      TEXT        NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 축제·행사. 기간이 있어 상시 방문지(places)와 따로 둔다. 열리는 장소를 찾으면 place_id로 잇는다.
CREATE TABLE place_events (
    id            BIGSERIAL    PRIMARY KEY,
    source        VARCHAR(16)  NOT NULL,
    source_id     VARCHAR(64)  NOT NULL,
    title         VARCHAR(255) NOT NULL,
    place_id      BIGINT       REFERENCES places (id),
    region        VARCHAR(100),
    country       CHAR(2)      NOT NULL,
    address       TEXT,
    latitude      NUMERIC(10, 8),
    longitude     NUMERIC(11, 8),
    starts_on     DATE,
    ends_on       DATE,
    venue         TEXT,
    hours_text    TEXT,
    fee_text      TEXT,
    homepage      TEXT,
    image_url     TEXT,
    image_license VARCHAR(64),
    overview      TEXT,
    fetched_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (source, source_id)
);

CREATE INDEX idx_place_events_dates ON place_events (country, ends_on);

ALTER TABLE places
    ADD COLUMN tourapi_common_at TIMESTAMPTZ,
    ADD COLUMN tourapi_images_at TIMESTAMPTZ,
    ADD COLUMN tourapi_info_at TIMESTAMPTZ;

COMMENT ON COLUMN places.tourapi_common_at IS '관광공사 detailCommon2(개요·홈페이지·전화·대표 이미지)를 받은 시각. 변경 목록에 오르면 비운다.';
COMMENT ON COLUMN places.tourapi_images_at IS '관광공사 detailImage2(추가 이미지)를 받은 시각.';
COMMENT ON COLUMN places.tourapi_info_at IS '관광공사 detailInfo2(입장료·이용 안내 같은 반복 정보)를 받은 시각.';

-- 웹 검색 공급자 상태. 막히거나(BLOCKED) 사람 확인을 요구하면(AUTH_REQUIRED) blocked_until까지 쓰지 않고 다음 공급자로 넘어가며,
-- 그 뒤 첫 질의가 시험 질의가 되어 되면 다시 쓴다. 사람 확인을 자동으로 통과시키지 않는다.
CREATE TABLE search_provider_state (
    provider           VARCHAR(16) PRIMARY KEY,
    state              VARCHAR(16) NOT NULL DEFAULT 'OK',
    blocked_until      TIMESTAMPTZ,
    consecutive_blocks SMALLINT    NOT NULL DEFAULT 0,
    last_ok_at         TIMESTAMPTZ,
    last_error         VARCHAR(300),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
