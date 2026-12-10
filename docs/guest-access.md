# 비회원 이용과 생성 입장 제한

로그인하지 않은 사람도 여행 조건 입력·일정 생성·조회·직접 편집·공유를 쓸 수 있다. 이 문서는 비회원 식별, 생성 횟수·요청 제한, 회원 전환, 운영 설정과 배포 순서를 정리한다.

## 비회원 식별

- 비회원은 `users`의 `role = GUEST` 행이다. 일정·대화 소유권 검사는 회원과 같은 `userId` 비교를 쓴다.
- 발급: 프론트 BFF가 세션이 없을 때 `POST /api/auth/guest`를 부른다. 응답은 access 토큰(역할 GUEST)과 `refresh_token` 쿠키(30일)다.
  - BFF는 access 토큰을 기존 `__session`(AES-256-GCM, HttpOnly, SameSite=Lax, 운영 Secure)에 `guest: true`와 함께 넣는다.
  - 미들웨어는 세션을 복호화하지 못해 `__guest` 표시 쿠키로 비회원을 가른다. 권한 판정에는 쓰지 않는다.
- 같은 IP의 발급은 시간당 5명이다(`guest.issue-per-ip-hour`). 공용 와이파이에서도 몇 명은 바로 쓸 수 있고, 시크릿 창·쿠키 삭제를 되풀이하는 것은 이 상한과 아래 IP 생성 상한이 막는다. 브라우저 지문은 쓰지 않는다.
- 비회원이 쓸 수 없는 API: `/api/users/profile`, `/api/users/me/withdrawal`(403 `AUTH_009`).
- 보존: 마지막 활동(발급·토큰 갱신) 뒤 30일이 지나면 `GuestPurgeJob`(매일 04:50 KST)이 일정·대화·생성 기록을 지우고 행을 탈퇴 상태로 둔다. 회원에 합친 비회원은 지우지 않는다.

## 클라이언트 IP

- 백엔드는 내부 ALB 뒤에 있고 보안 그룹상 웹 서버(BFF)만 부를 수 있다. 그래서 BFF가 보낸 `X-Client-Ip`를 믿는다.
- BFF는 공개 ALB가 `X-Forwarded-For` 끝에 붙인 값을 쓴다. 앞쪽 값은 브라우저가 지어낼 수 있다. 브라우저가 보낸 `X-Client-Ip`는 BFF가 백엔드 헤더를 새로 만들어 버려진다.
- BFF의 모든 백엔드 호출(프록시·세션 확인·토큰 갱신·로그아웃·OAuth 콜백·공유 화면 SSR)이 이 헤더를 붙인다. 세션도 헤더도 없는 요청은 내부 호출로 보고 익명 상한에서 뺀다. 내부 ALB 주소 하나로 묶으면 서비스 전체가 한 상한을 나눠 쓴다.
- IPv6는 /64로 묶는다. 공개 ALB는 지금 IPv4만 받는다(`ip_address_type` 기본값).
- 전제: 공개 ALB의 `xff_header_processing_mode`가 기본값(append)이고 웹 앞에 다른 프록시가 없다. CloudFront를 웹 앞에 두거나 dualstack으로 바꾸면 BFF의 `clientIp`를 다시 본다.
  - 운영 확인(읽기 전용): `aws elbv2 describe-load-balancer-attributes --load-balancer-arn <public-alb-arn>`에서 `routing.http.xff_header_processing.mode`가 `append`인지 본다.

## 생성 입장 제한 (`GenerationAdmission`)

생성 요청(직접 생성·대화 확인)마다 Valkey Lua 한 번으로 판정하고 예약한다. 여러 서버·동시 요청에서도 같은 판정을 본다.

| 제한 | 대상 | 초기값 | 설정 |
|---|---|---|---|
| 연속 요청 간격 | 모두 | 30초 | `GENERATION_MIN_INTERVAL` |
| 서버 전체 동시 생성 | 모두 | 12 | `GENERATION_GLOBAL_CONCURRENT` |
| 누적 성공 생성 | 비회원 | 5회 | `GUEST_GENERATION_LIMIT` |
| 같은 IP 생성 시도(24시간) | 비회원 | 15회 | `GUEST_GENERATION_PER_IP_DAILY` |
| 전체 비회원 생성 시도(24시간) | 비회원 | 500회 | `GUEST_GENERATION_GLOBAL_DAILY` |
| 생성 시도(24시간) | 회원 | 없음(0) | `MEMBER_GENERATION_DAILY` |
| LLM 비용(하루, KST) | 모두 | $10, 비회원은 그 50%까지 | `LLM_DAILY_USD_LIMIT`·`LLM_GUEST_SHARE` |

- 회원은 생성 총횟수·일일 횟수 제한이 없다. 악용은 연속 요청 간격·동시 생성 1건·전체 동시 생성·LLM 비용 상한·자동화 신호로 막는다.
- LLM 비용은 모든 응답의 토큰 사용량을 단가표로 바꿔 센다(`LlmUsageMeter`, `AnthropicClient` 한 곳). 단가는 `llm.budget.prices`로 바꾼다. 배치 프로필은 `llm.budget.scope=batch`로 따로 세어 보강 배치가 사용자 생성을 닫지 않는다. 비용이 상한의 50%·80%·100%를 넘을 때 경고 로그를 남긴다.
- 비용 상한에 닿으면 새 생성과 대화 해석을 받지 않는다(429 `PLANNING_017`). 이미 시작한 생성은 끝까지 돈다.
- 비회원 횟수는 시작할 때 예약하고, 일정을 저장하면 확정, 그 밖의 끝(실패·취소·만료)은 반환한다. 예약은 만료 시각을 점수로 둔 ZSET이라 서버가 죽어도 15분 뒤 풀린다. 동시에 요청해도 "확정 + 진행 중 예약"이 5를 넘지 않는다.
- 저장한 작업은 예약이 먼저 반환됐어도(저장 직전 취소) 작업마다 한 번 확정한다. 다시 만들기 요청은 곧 취소될 자기 진행 중 작업의 예약을 세지 않는다.
- 누적 횟수는 비회원 세션을 갱신할 때마다 함께 연장되어 세션보다 먼저 사라지지 않는다.
- 시도 수(IP·일일)는 반환하지 않는다. 실패 요청을 되풀이해 LLM 비용을 쓰는 것을 막는다. 일정이 예산을 맞추지 못하는 등 저장 관문에서 거부되면 성공 쿼터나 사용자 실패에 합산하지 않는다. 입력 검증 반복 실패 차단은 별도로 적용한다.
- 같은 사용자의 진행 중 생성은 1개다. 간격이 지난 새 요청은 기존 작업을 취소한다.
- 직접 생성 API(`POST /api/itineraries/generate`)는 `Idempotency-Key` 헤더(8~64자)로 같은 요청의 재전송에 같은 jobId를 준다(10분). 먼저 온 요청이 아직 입장 판정 중이면 409다. 화면의 생성은 대화 확인으로 시작하고, 대화 버전으로 이미 멱등이다.
- 한도에 닿으면 429와 `Retry-After`를 준다. 코드: `PLANNING_016`(간격), `PLANNING_017`(혼잡), `PLANNING_004`(비회원 횟수), `PLANNING_018`(일일).
- Valkey가 응답하지 않으면 비회원 생성은 막고 회원은 통과시킨다.

## 일반 API 요청 상한 (`ApiRateLimitFilter`)

| 버킷 | 초기값 | 설정 |
|---|---|---|
| 세션(회원·비회원)당 분당 | 240 | `RATE_LIMIT_USER_PER_MINUTE` |
| 세션 없는 IP당 분당 | 120 | `RATE_LIMIT_ANONYMOUS_PER_MINUTE` |
| 장소 사진 IP당 분당 | 600 | `RATE_LIMIT_PHOTO_PER_MINUTE` |
| 비회원 대화 답 IP당 하루 | 300 | `RATE_LIMIT_GUEST_CHAT_PER_IP_DAILY` |

- 생성 스트림(SSE)은 세지 않는다. 카운터를 읽지 못하면 통과시킨다.
- 10분 동안 429를 60번 받은 IP는 자동화로 보고 1시간 동안 비회원 발급·비회원 생성을 막는다(`AbuseSignals`). 회원과 이미 받은 비회원 세션의 조회는 막지 않는다.

## 회원 전환

- 비회원 세션으로 로그인하면 BFF가 `refresh_token` 쿠키 값을 `guestRefreshToken`으로 OAuth 콜백에 함께 보낸다. 이 토큰을 가진 사람만 그 비회원의 데이터를 옮길 수 있다.
- 로그인 트랜잭션 안에서 일정·대화·편집 기록·생성 기록의 `user_id`를 회원으로 바꾸고 비회원 행에 `merged_into_user_id`를 남긴다. 회원 쪽 진행 중 대화는 보관하고 비회원 대화를 이어 쓴다. 옮기는 행의 version을 올려, 같은 때 저장하던 대화 답은 충돌로 다시 불러온다.
- 회원 행을 공유 잠금해 탈퇴와 겹치면 옮기지 않는다. 비회원 행은 배타 잠금해 두 로그인이 동시에 합쳐도 한 번만 옮긴다.
- 회전된 비회원 토큰은 동시 갱신 유예(10초) 안에서만 소유 증명으로 받는다.
- 커밋 뒤 비회원 refresh 토큰을 지우고 access 토큰을 바로 거부한다. 반복 실패·부적절 표현 차단 카운터는 회원으로 옮긴다. 이 정리가 실패해도 합친 비회원은 DB 상태로 refresh·쓰기가 거부된다.
- 같은 비회원으로 다시 합치기를 요청하면 아무것도 바꾸지 않는다. 회원 토큰·모르는 토큰으로는 옮기지 않는다.
- 끝난 회원 세션은 비회원으로 바꾸지 않고 로그인 화면으로 보낸다. 요청 상한(429)·서버 오류로 세션을 확인하지 못하면 세션을 지우지 않는다.
- 전환 중에 끝난 생성은 회원 소유로 저장되고(`ActiveUserGuard.lockOwner`), 생성 화면은 로그인 뒤에도 같은 작업을 이어 받는다(`sameOwner`).
- 공유 링크는 보기 권한만 준다. 수정은 소유자만 한다.

## LLM 없는 생성 흐름 검증

실제 LLM을 부르지 않고 입장 예약부터 결과 화면까지 돈다. 입력 보강은 요청만으로 만들고, 초안·편집은 기록(DraftEvalRunner 형식)을 프롬프트로 찾아 돌려주며, 이야기는 만들지 않는다(`LlmReplay`).

```bash
# 장소가 있는 DB 복사본에서(로컬 개발 DB·평가 원본을 바꾸지 않는다). 지금 코드의 마이그레이션까지 적용된 복사본이어야 한다
java -jar build/libs/shg-trip-0.0.1-SNAPSHOT.jar --spring.profiles.active=local,llm-replay \
  --spring.datasource.url=jdbc:postgresql://localhost:5432/trip_p5_kr \
  --llm.replay.drafts=../eval-records/b43/r10 --eval.offline-embeddings=true
cd ../shg-trip-front && npm run build && npx next start -p 3000 &
npm run e2e:replay
```

## 운영 반영

- 마이그레이션 V77(`users` 역할 GUEST·`merged_into_user_id`·`last_active_at`)은 열 추가와 제약 교체만 한다. 기존 행은 바뀌지 않는다.
  - 되돌리기: GUEST 행이 생기기 전이면 `ALTER TABLE users DROP COLUMN merged_into_user_id, DROP COLUMN last_active_at; ALTER TABLE users DROP CONSTRAINT chk_users_role, ADD CONSTRAINT chk_users_role CHECK (role IN ('USER','ADMIN'));` 뒤 `flyway_schema_history`의 V77 행을 지운다. GUEST 행이 생긴 뒤에는 그 행부터 정리해야 한다.
- 배포 순서: 백엔드 → 프론트. 프론트가 먼저 나가면 비회원 발급이 404라 세션 없는 사용자는 로그인 안내를 본다. 백엔드만 나간 동안 옛 프론트의 생성 한도 배지는 회원에게 한도 숫자를 보이지 못한다(`limit`이 null).
- Valkey 키 추가: `generation:*`(입장), `guest:issue:*`, `rate:*`, `abuse:*`. 모두 TTL이 있다.

## 배포 체크리스트

배포 전에 하나씩 확인한다. 운영 조회는 읽기 전용 명령만 쓴다.

- [ ] 공개 ALB `routing.http.xff_header_processing.mode`가 `append`다(`aws elbv2 describe-load-balancer-attributes --load-balancer-arn <public-alb-arn>`). `preserve`·`remove`면 BFF가 브라우저 IP를 알 수 없다.
- [ ] 공개 ALB `ip_address_type`이 `ipv4`다. dualstack이면 IPv6 /64 묶음이 동작하는지 다시 본다.
- [ ] 웹(ECS 3000) 앞에 공개 ALB 말고 다른 프록시·CDN이 없다. 생기면 BFF `clientIp`가 그 프록시 주소를 사용자 IP로 보게 된다.
- [ ] 백엔드 보안 그룹이 내부 ALB(웹 보안 그룹)에서만 8080을 받는다. 백엔드를 밖에서 부를 수 있으면 `X-Client-Ip`를 위조할 수 있다.
- [ ] 운영 태스크 `SPRING_PROFILES_ACTIVE`에 `llm-replay`가 없다(있으면 `prod`·`batch`와 함께 기동 실패한다).
- [ ] 제한값 환경변수를 정했다. 정하지 않으면 위 표의 기본값이다: `GENERATION_MIN_INTERVAL`, `GENERATION_GLOBAL_CONCURRENT`, `GUEST_GENERATION_LIMIT`, `GUEST_GENERATION_PER_IP_DAILY`, `GUEST_GENERATION_GLOBAL_DAILY`, `MEMBER_GENERATION_DAILY`, `GUEST_ISSUE_PER_IP_HOUR`, `GUEST_SESSION_TTL`, `GUEST_RETENTION`, `RATE_LIMIT_*`, `LLM_DAILY_USD_LIMIT`, `LLM_GUEST_SHARE`.
- [ ] `LLM_DAILY_USD_LIMIT`가 남은 API 크레딧·월 예산과 맞는다. 상한 50%·80%·100% 경고 로그(`LLM 일일 비용`)를 CloudWatch 알람에 연결할지 정한다.
- [ ] 배치 태스크는 `llm.budget.scope=batch`(application-batch.yml)라 서비스 상한과 따로 센다.
- [ ] 마이그레이션 V77을 적용하고 되돌리기 SQL을 확인했다.
- [ ] 배포 순서: 백엔드 → 프론트. 프론트 `SESSION_SECRET`은 그대로 둔다(바꾸면 비회원 세션이 모두 끊겨 비회원 일정을 잃는다).
