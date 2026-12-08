# AGENTS.md

shg-trip 백엔드(Spring Boot 3.5, Java 21). 서비스 개요는 [README.md](README.md)에 있고, 로컬 실행은 아래 명령을 따른다. 설명과 커밋 메시지는 한국어로 쓰고, 코드·식별자는 영어로 쓴다.

## 명령

```bash
docker compose up -d                 # PostgreSQL(pgvector) · Valkey · LocalStack
./gradlew bootRun                    # 로컬 개발 서버, .env 자동 로드
./gradlew test                       # 단위 테스트 (integration 태그 제외)
./gradlew integrationTest            # 통합 테스트 (docker compose 필요)
./gradlew test --tests "*XxxTest"    # 특정 테스트
```

`.env`는 `.env.example`을 복사해 만든다. 직접 채울 키는 `DB_PASSWORD`(`docker-compose.yml`과 같은 값), `OPENAI_API_KEY`, OAuth 클라이언트 한 쌍 이상이고 나머지는 로컬 기본값이 있다. LLM 공급자·모델은 작업별로 `application.yml`의 `llm.routing`에서 고르고(`LLM_ENABLED_PROVIDERS`, `LLM_MODEL_*`), 꺼진 공급자로 가는 경로가 있으면 기동하지 않는다.

배치는 `SPRING_PROFILES_ACTIVE=batch`, 품질 평가는 `--spring.profiles.active=local,eval --eval.mode=trip --eval.drafts=<기록 폴더> --eval.out=<결과 폴더>`로 jar를 한 번 실행한다(`DraftEvalRunner`). 기록된 초안과 편집으로 `TripPlanner` 흐름을 다시 짓고 `ItineraryRules`로 검사한다(생성 모델은 부르지 않고 근처 검색 질의 임베딩만 부른다). `--eval.draft-requests`(요청 JSON 줄)와 `--eval.draft-ids`를 주면 기록이 없는 id만 초안 경로 모델로 먼저 기록하고, `--eval.enrich=true`면 입력 보강도 기록에 남긴다. 대화형 입력은 `--eval.mode=chat --eval.conversations=scripts/eval/chat-conversations.jsonl --eval.user-id=<id> --eval.out=<폴더>`(`ChatEvalRunner`, 대화 해석 경로만)로 대화를 실제 서비스 경로대로 진행해 확인 직전의 생성 요청(`requests.jsonl`)을 만들고, 그 파일을 `--eval.draft-requests`로 넣어 일정을 받은 뒤 `scripts/eval/chat-score.py`로 채점한다. 초안 장소 이름 연결만 다시 재려면 `--eval.mode=resolve --eval.names=<[{"id","regions","name","kind","local"}] JSON> --eval.out=<폴더>`(`ResolveEvalRunner`, 호출 없음)로 이름마다 연결 결과와 근거(EXACT·ALIAS·VARIANT·FUZZY)를 TSV로 남긴다. 목록 밖 여행지(시·군·마을) 연결은 `--eval.mode=towns --eval.towns=scripts/eval/towns-kr.json --eval.out=<폴더>`(`TownEvalRunner`, 호출 없음)로 찾은 중심·반경·둘레 지역·역할별 장소 수를 TSV로 남긴다. 요청 세트는 `scripts/eval/gen-requests.py`(같은 시드면 같은 세트, `--scope overseas`), 장소 사실 `place_facts`는 `scripts/eval/place-facts.py`(Haiku, 로컬 복사본 DB 전용)로 만든다. LLM을 부르는 실행은 끝난 뒤 프로세스가 종료됐는지 확인한다.

## 구조

- `domain/planning`: 생성 파이프라인. `TripGenerationExecutor`가 입력 보강 → `DraftRequestFactory`(요청을 초안 입력으로) → `TripPlanner`(초안 `DraftCallGenerator` → `DraftItineraryPlanner`·`DayBuilder`가 장소·시각 확정 → `ItineraryRules` 검사 → 지킬 수 없는 위반이 있을 때만 한 번 편집) → 저장 순으로 돌린다. 사용자가 뺄 것은 `TripExclusions` 한 곳에서 판정하고, 장소 사실(`place_facts`의 방문 가치·상위 장소·휴무 요일)은 `PlaceFactsReader`로 읽는다. 튜닝 상수는 `ScheduleTuning` 한 곳에 둔다. 검사는 `ItineraryRules` 한 벌이다. HARD는 지킬 수 없는 일정이라 편집을 부르고 저장 관문(`QualityGate`)이 막는다. SOFT는 저장을 막지 않고, 고칠 수 있는 것만 안내로 남긴다. 하루 배치안은 `DayScore` 감점으로 고른다. 요청 자체로 지킬 수 없는 조건(음식 충돌·운전 불가·기간 내내 휴무·장소 데이터 부족)은 `TripFeasibility` 한 곳에서 판정하고, 대화(`TripFeasibilityQuestions`)가 그 턴에 되묻는다. 모델이 피할 음식과 부딪히는 바람을 스스로 지우면 그 지우기는 받지 않는다.
- `domain/tripchat`: 대화형 입력. 생성 요청은 `TripRequestMapper` 한 곳에서만 만든다.
- 비회원: GUEST 역할 사용자(`GuestAccountService`), 생성 입장 제한은 `GenerationAdmission` 한 곳, 일반 요청 상한은 `ApiRateLimitFilter`다([docs/guest-access.md](docs/guest-access.md)).
- `domain/place/batch`: `batch` 프로필 전용 적재·보강·임베딩 작업. 보강 규칙(`PlaceEnrichment`)과 임베딩(`PlaceEmbedder`)만 프로필 없이 웹에서도 쓴다.
- `place-pipeline/pipeline/cycle.py`: 나라별 장소 수집 주기(원천 변경 → 증분 웹 수집 → 전화 API → 사이트 목록 → 반영·보강·임베딩). 나라마다 다른 값은 `place-pipeline/countries/<코드>.json`에만 둔다([docs/place-collection-cycle.md](docs/place-collection-cycle.md)).
- `domain/place/enrich`: 생성 중 카탈로그에서 승격한 장소의 즉시 보강(`PromotedPlaceEnricher`). 승격 커밋 뒤 바로 시작하고, 남은 요청(`place_enrich_requests`)은 1분 주기 작업이 다시 맡는다. 운영 프로필에서만 켜져 있다. 구축 때 Wikidata와 견준 카탈로그(`wikidata_checked`)에서 승격한 장소는 Wikidata 매칭 시각을 받아 배치 보강도 이어받는다(즉시 보강이 꺼진 환경·실패가 이어질 때).
- `global/llm`: LLM 호출 공통 영역. 호출부는 작업 목적(`LlmTask`)만 정해 `LlmClient`(실시간)·`LlmBatchClient`(Batch)로 부른다. 꺼진 공급자 차단·재시도·비용 기록·지표는 `LlmGateway` 한 곳에서, 요청 변환·인증·오류 분류·사용량 변환은 공급자 어댑터(`openai/`·`anthropic/`)가 맡는다. 다른 공급자·모델로 넘기는 대체 호출은 하지 않는다.
- `src/main/resources/prompts/`: LLM 프롬프트, `db/migration/`: Flyway.

## 규칙

- 응답은 `ApiResponse.success(data)` / `ApiResponse.error(ErrorCode)`로 감싼다. 비즈니스 예외는 `BusinessException(ErrorCode.X)`이고, 새 에러는 `ErrorCode`에 추가한다.
- Service 클래스는 `@Transactional(readOnly = true)`, 변경 메서드에만 `@Transactional`을 붙인다. Entity를 그대로 반환하지 않고 DTO로 바꾼다.
- 스키마 변경은 새 `V{n}__설명.sql`로만 한다. 기존 마이그레이션은 고치지 않는다(`ddl-auto=validate`).
- `@Async` 메서드가 같은 클래스의 `@Transactional` 메서드를 부르면 프록시가 걸리지 않는다. `ItinerarySaveHelper`처럼 별도 빈으로 뺀다.
- `@Modifying` 쿼리에는 `@Transactional`을 직접 붙인다. `@Async` 호출부에는 트랜잭션이 없다.
- DB·Valkey가 필요한 테스트는 `@Tag("integration")`을 붙인다. Testcontainers는 쓰지 않고 docker compose 인프라에 붙는다. 속성 테스트는 jqwik을 쓴다.
- SQL은 파라미터 바인딩만 쓰고, 비밀값은 환경변수로 받는다.

## 일정 품질 작업

- 생성부터 돌리지 않는다. 기록된 초안 재생(`--eval.mode=trip`)과 `scripts/quality_metrics.sql`로 먼저 재고, 기준선은 [docs/eval-baseline.md](docs/eval-baseline.md)다. 여행자가 바로 문제로 느끼는 결함(같은 곳 쪼개기·어두운 야외·긴 공백·늦은 종료 등)은 `scripts/eval/traveler-checks.py`로 센다.
- 생성 요청 바디는 `ItineraryGenerateRequest` 필드명과 대조한다. 이름이 틀린 필드(`transportMode` 등)는 조용히 무시되고 기본값으로 떨어진다.
- 프롬프트 문구로 설득하기보다 후보 풀(`VectorSearchQueryService`)과 결정론 단계를 먼저 고친다.
- 여러 코드 경로 중 일부에만 있는 검증을 의심한다. 장소 판정은 `PlaceCategoryConstants`의 공용 게이트를 거치게 한다.

## 주석

- 코드만 봐서는 알 수 없는 이유만 현재형 한두 문장으로 남긴다. 이 코드가 없으면 무엇이 틀리는지를 쓴다.
- 코드를 말로 옮긴 것, 작업 경위·과거 사건·실측 서술, 대시(—)로 문장을 잇는 것은 쓰지 않는다. 튜닝 상수의 근거는 현재형 한 줄(예: `제주 관광지 체류시간 중앙값`)로 쓴다.

## 커밋

- 커밋과 푸시는 사람이 한다. 에이전트는 브랜치 작업과 커밋 메시지 초안까지만 한다.
- 제목은 `type: 무엇 + 무엇 수정|추가|전환|제거`(`feat` `fix` `refactor` `chore` `docs`), 본문은 `- `로 시작하는 명사형 bullet이다.
