# SHG trip API

여행 조건을 받아 날짜별 방문 순서와 시간을 계산하는 Spring Boot API입니다. 언어 모델이 방문할 장소를 제안하면 서버가 제안된 이름을 PostgreSQL의 장소와 연결하고, 영업시간과 이동 시간을 반영해 일정을 짭니다.

[myshgtrip.com](https://myshgtrip.com) · [경주 2박 3일 코스](https://myshgtrip.com/trips/gyeongju/2nights-3days-photo) · [프런트엔드](https://github.com/byunggwan-kim0918/shg-trip-front)

## 일정을 저장하는 기준

여수 1박 2일 일정을 검증할 때 두 사람이 쓸 수 있는 돈은 최대 30만 원이었습니다. 디저트를 빼고 다시 계산해도 예상 비용은 328,242원이었습니다.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/itinerary-generation-dark.png">
  <img src="docs/images/itinerary-generation.png" alt="서버는 일정을 검증한 뒤 저장합니다. 여수 2인 여행의 경우 확인액과 추정액의 합이 328,242원으로 30만 원 이하의 대안을 찾지 못해 저장을 보류했습니다.">
</picture>

가격을 확인한 항목은 101,700원이었고, 나머지 226,542원은 추정액입니다. 가격을 모르는 항목도 네 개 남았습니다. [검토한 대안](docs/phase5-first-generation-acceptance.md#L64) 가운데 예산 안에 다녀올 수 있다고 확인한 일정이 없어 저장을 보류했습니다.

### 초안 수정

서버는 필수 조건을 어긴 항목 중 [일정 배치를 바꿔 해결할 수 있는 문제](src/main/java/com/shg/trip/shgtrip/domain/planning/service/TripPlanner.java#L424)만 골라 모델에 한 번 수정을 요청합니다. 숙소에서 바로 출발해도 비행기를 탈 수 없는 경우처럼 순서를 바꿔도 해결되지 않는 문제는 [수정 대상에서 제외합니다](src/main/java/com/shg/trip/shgtrip/domain/planning/service/ItineraryRules.java#L58).

수정안은 [원안보다 필수 조건 위반이 줄어야](src/main/java/com/shg/trip/shgtrip/domain/planning/service/TripPlanner.java#L307) 채택합니다. 위반이 줄었더라도 새로 놓치는 예약이 생기거나, 충족한 요청 수가 줄거나, 원안에서 가능했던 체험이 빠지면 원안을 유지합니다.

### 생성 중 연결이 끊긴 경우

생성 중에는 진행률을 보냅니다. [저장 검사](src/main/java/com/shg/trip/shgtrip/domain/planning/service/ItinerarySaveHelper.java#L82)를 통과하면 DB에 일정을 저장하고, [날짜별 목록과 완료 이벤트](src/main/java/com/shg/trip/shgtrip/domain/planning/service/TripGenerationExecutor.java#L321)를 `step-stream`, `complete` 순서로 보냅니다.

완료 이벤트를 받지 못했다면 `GET /api/itineraries/generate/{jobId}/result`로 일정 ID를 조회할 수 있습니다. 서버는 작업 ID로 결과를 찾을 수 있도록 [Valkey에 일정 ID와 사용자 ID를 10분간 보관합니다](src/main/java/com/shg/trip/shgtrip/domain/planning/service/GenerationResultStore.java#L18). 이 시간이 지나도 저장한 일정은 PostgreSQL에 남습니다.

## 고정한 초안으로 다시 계산한 결과

저장한 초안을 다시 사용하면 모델을 호출하지 않고 일정 계산 규칙을 비교할 수 있습니다. 아래는 [2026년 12월 3일 검증 기록](docs/phase5-first-generation-acceptance.md#L13)의 후속 실행 결과입니다. 한 여행에 여러 요청이 들어갈 수 있어 여행 수와 요청 수가 다릅니다.

| 표본 | 여행 수 | 충족한 요청 / 전체 요청 | 필수 조건 위반(HARD) |
| --- | ---: | ---: | ---: |
| 한국 | 51 | 106 / 106 | 0 |
| 일본 `rec` | 45 | 75 / 92 | 4 |
| 일본 `rec-local` | 45 | 73 / 92 | 4 |

일본 표본의 [팜 도미타 온실 사례](docs/phase5-first-generation-acceptance.md#L167)에서는 대중교통으로 15시 51분에 도착할 수 있었습니다. 당시 검증에 쓴 폐장 시각은 16시여서 관람할 수 있는 시간은 9분이었습니다. 요청한 90분을 확보하지 못해 해당 요청은 미충족으로 집계했습니다.

## 배포 구조

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/system-architecture-dark.png">
  <img src="docs/images/system-architecture.png" alt="API 요청은 공개 ALB, Next.js BFF, 내부 ALB를 거쳐 Spring Boot에 도착합니다. 정적 파일은 CloudFront가 S3에서 가져옵니다.">
</picture>

Next.js와 Spring Boot는 [각각 별도 ECS Fargate 서비스](terraform/ecs-service.tf)로 실행합니다. [공개 ALB](terraform/alb.tf)는 Next.js로, [내부 ALB](terraform/ecs.tf#L251)는 Spring Boot로 요청을 전달합니다. 정적 파일은 [CloudFront와 S3](terraform/web-assets.tf)에서 제공합니다.

## 장소 데이터

Foursquare OS Places, 한국관광공사 TourAPI, Wikidata 등에서 받은 장소 정보를 보강해 PostgreSQL에 저장합니다. 일정에 넣을 식당과 숙소 후보를 찾을 때 pgvector를 사용합니다. 수집과 반영 절차는 [장소 데이터 파이프라인](docs/place-batch-pipeline.md)에서 볼 수 있습니다.

## 로컬에서 실행

Java 21과 Docker Compose가 필요합니다. Compose는 PostgreSQL(pgvector), Valkey, LocalStack을 실행합니다.

```sh
git clone https://github.com/byunggwan-kim0918/shg-trip-back.git
cd shg-trip-back
```

저장소 루트에서 `.env.example`을 `.env`로 복사한 뒤 다음 값을 설정합니다.

| 설정 | 용도 |
| --- | --- |
| `DB_PASSWORD` | `docker-compose.yml`의 PostgreSQL 비밀번호 설정과 같은 값을 넣습니다. |
| `JWT_SECRET` | 32바이트 이상의 키를 Base64URL로 인코딩해 설정합니다. `local` 프로필의 기본 키를 쓰려면 `.env`에서 이 줄을 지웁니다. |
| `OPENAI_API_KEY` | 실제 대화 해석·일정 생성·임베딩에 사용합니다. |
| OAuth 클라이언트 ID·시크릿 | 소셜 로그인을 확인할 때 사용할 제공자의 한 쌍을 설정합니다. |

```sh
docker compose up -d
./gradlew bootRun
```

Windows PowerShell에서는 `./gradlew bootRun` 대신 `.\gradlew.bat bootRun`을 실행합니다. [로컬 헬스 체크](http://localhost:8080/actuator/health)에서 `UP`이 표시되면 API가 실행 중입니다.

### 첫 API 요청

로컬에서 비회원 세션을 발급받아 장소를 검색합니다. 이 예제는 모델을 호출하지 않습니다.

```powershell
$api = 'http://localhost:8080'
$guest = Invoke-RestMethod -Method Post -Uri "$api/api/auth/guest"
$headers = @{ Authorization = "Bearer $($guest.data.accessToken)" }
$keyword = [uri]::EscapeDataString('동궁과 월지')
Invoke-RestMethod -Uri "$api/api/places/search?keyword=$keyword" -Headers $headers |
    ConvertTo-Json -Depth 6
```

정상 응답은 `success: true`와 `data.content`를 포함합니다. 장소를 적재하지 않은 DB에서는 목록이 비어 있을 수 있습니다.

웹에서 새 일정을 생성하려면 [프런트엔드](https://github.com/byunggwan-kim0918/shg-trip-front)와 여행지의 장소 데이터가 필요합니다.

## 테스트

```sh
./gradlew test
./gradlew integrationTest
```

통합 테스트는 Compose 인프라가 실행 중이어야 합니다. Windows PowerShell에서는 `.\gradlew.bat`를 사용합니다.

- [일정 품질 평가](docs/eval-baseline.md)
- [LLM 공급자와 작업별 모델 설정](docs/llm-provider-routing.md)
- [인프라 구성과 배포](terraform/README.md)

## 라이선스

All rights reserved. [LICENSE.md](LICENSE.md)
