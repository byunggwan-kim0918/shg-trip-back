# 나라별 장소 수집 주기 (국가 공통 배치)

한 번 실행(`python -m pipeline.cycle --country all`)으로 켜진 나라마다 원천 변경 확인 → 증분 수집(주소·검색·받기·추출) → 전화
공개 API → 전문 사이트 목록 → 반영·보강·임베딩을 잇는다. 사람이 장소 목록을 만들거나 단계마다 명령을 내리지 않는다.
웹 검색·페이지 분석·추출에는 LLM을 쓰지 않고(규칙은 [place-web-facts.md](place-web-facts.md)), 장소 분류·보강·임베딩은 기존
배치 jar 단계를 그대로 쓴다.

## 나라 설정

`place-pipeline/countries/<ISO 코드>.json` 하나가 한 나라다. 수집 엔진은 하나이고 나라마다 다른 값은 이 파일에만 둔다.

| 키 | 내용 |
|---|---|
| `enabled` | `--country all`에서 돌지 |
| `languages`·`local_script`·`timezone`·`currency` | 현지어 라벨(로마자 이름 검색어), 좌표 지명 표기, 금액 규칙(`facts.py CURRENCIES`) |
| `database` | 장소 DB DSN 환경변수 이름, 배치 jar 실행 명령 환경변수 이름 |
| `admin` | 행정구역 사전(GeoNames 덤프). 주소에 시·구가 없는 장소에 좌표로 시·구 이름을 붙인다 |
| `sources`·`catalog` | 원천 스냅샷(Overture·FSQ·OSM)과 전국 카탈로그 Parquet |
| `public_apis` | 장소 하나에 답이 하나인 공개 API(카카오 로컬 전화, 네이버 지역·이미지)와 하루·실행당 상한 |
| `search` | 검색 공급자 순서, 질의마다 합칠 공급자 수, 실행당 질의 상한, 빠진 사실별 검색 낱말 |
| `sites` | 사이트 단위 목록 수집 어댑터(`pipeline/web/sites.py SITES`) |
| `limits` | 작업 스레드, 실행당 장소 수, 실행당 사이트 지역 수 |
| `opendata`·`hotpepper` | 지자체 CKAN 카탈로그와 세트 제목, Hot Pepper 캐시 기한(`cache_hours`)·갱신 간격(`refresh_hours`) |
| `java_stages` | 배치 jar 작업(sources·apply)마다 켤 단계 스위치. 나머지 단계는 모두 끈다 |
| `cadence` | 작업 주기(`12h`·`1d`·`7d`·`30d`). 없는 작업은 그 나라에서 돌지 않는다 |
| `refresh` | 장소 상태별 다음 시각(완료 30일, 빠진 사실 7·30·90일, 일시 실패 1일, 검색 한도 12시간) |

새 나라는 설정 파일 하나를 더한다. 통화 규칙이 없으면 `facts.py CURRENCIES`에 한 줄, 전문 사이트가 있으면 `sites.py SITES`에
어댑터 하나를 더한다. 설정 검사(`countries.validate`)가 모르는 작업·기간 형식·규칙 없는 통화를 실행 전에 막는다.

## 작업

| 작업 | 하는 일 | 기본 주기 |
|---|---|---|
| `sources` | 배치 jar: 관광공사 변경 목록·상세·행사(한국), Wikidata 매칭 | 한국 1일, 일본 7일 |
| `opendata` | 지자체 오픈데이터(CKAN) 표준 세트마다 최신 CSV 하나를 3초 간격으로 받아 이름·거리로 맞춘다. 403·429가 3번 이어지면 멈추고 실패로 남긴다 | 일본 30일 |
| `snapshots` | 원천 스냅샷 판(매니페스트 지문)이 바뀌면 모든 장소를 그 판과 다시 맞춘다(네트워크 없음). 전화·OSM 영업시간 사실과 홈페이지 후보를 남기고, 새 주소가 생긴 장소는 URL_FOUND로 앞에 둔다. 2만 곳 묶음마다 커서(`batch_cursors snapshots:<코드>`). 판을 다 돌면 All The Places(CC0) 체인 지점 영업시간·전화를 브랜드+지점명·거리로 맞춰 남긴다(`atp.py`) | 1일(판이 그대로면 건너뜀) |
| `revalidate` | 판정 규칙 판(`revalidate.fingerprint`: subject 낱말표·판정 코드·호스트 표)이 바뀌면 확정한 검색·사이트 연결을 저장된 제목·발췌로 다시 판정한다. 제목 주체가 다른 대상·유형이면 거절하고 사유·판(`reject_reason`·`rules_version`)을 남긴다. 사실은 대체됨으로 둔다. 묶음 글은 후보로 내리고, 발췌로 확정할 수 없는 판정(제목에 이름 없음·주소 충돌)은 판정을 비워 다음 수집이 원문으로 다시 판정한다. 예전 판으로 거절한 연결도 지금 규칙으로 다시 보고, 거절 사유가 없어졌으면 다시 받게 한다. 받지 않는 종류로 바뀐 호스트(api_only)의 사실도 거둔다 | 1일(판이 그대로면 건너뜀) |
| `hotpepper` | 일본 음식점: 좌표 칸(반경 3km, 1,000곳 넘으면 넷으로 나눔) 목록으로 가게를 받아 이름·거리로 잇고, 이어 둔 가게를 20개씩 다시 받는다 | 12시간 |
| `crawl` | 증분 대기열에서 장소를 맡아 주소 모으기(원천·OSM·Wikidata) → 검색(빠진 사실만) → 받기·하위 페이지·렌더링 → 추출 → 장소 상태 | 1일 |
| `phones` | 전화번호 없는 장소를 공개 API에. 못 찾은 장소는 90일 뒤 다시 묻는다 | 1일 |
| `sites` | 전문 사이트 지역 목록. 지역 커서(`batch_cursors site:<이름>`)로 실행마다 limits.site_areas_per_run곳씩 이어서 돌아 한 바퀴에 약 일주일 | 일본 1일(300곳) |
| `apply` | 배치 jar: 사실·사진 반영, 공용 사진, 역할, 보강(Haiku), 임베딩. 반영한 장소에 `applied_at` | 1일 |

작업마다 배치 실행 이력 `batch_runs`(stage `cycle:<작업>`, `country`)에 RUNNING → SUCCESS·FAILED·SKIPPED를 남긴다. 주기가 지나지 않은 작업은 건너뛰고, FAILED는 다음
실행이 다시 돈다. 나라마다 advisory lock(`place-cycle:<코드>`)을 잡아 같은 나라를 두 프로세스가 함께 돌리지 않고, 잠금을 잡으면
남은 RUNNING(죽은 프로세스)을 FAILED로 닫는다. 한 작업·한 나라의 실패는 다음 작업·다른 나라를 멈추지 않는다.

## 외부 API 한도와 이용 조건

- 키는 환경변수로만 받는다: `NAVER_HUB_CLIENT_ID`·`NAVER_HUB_CLIENT_SECRET`(NAVER API HUB), `HOTPEPPER_API_KEY`, `KAKAO_REST_API_KEY`.
- 하루·분·월 한도는 `countries/apis.json` 한 곳에 두고 Valkey 카운터로 나라·프로세스가 함께 센다. 나라 몫은 나라 설정
  `search.daily_limits`·`public_apis.*.daily_limit`이다. 한도에 닿으면 그 공급자만 멈추고 나머지 작업은 계속한다. 분당 한도는
  다음 분까지 기다린다. 429·401은 그날 그 공급자를 멈춘다. 무료 한도를 넘는 호출은 하지 않는다.
- NAVER API HUB: 주소 `naverapihub.apigw.ntruss.com/search/v1/{webkr,blog,local,image}`, 헤더 `X-NCP-APIGW-API-KEY-ID`·
  `X-NCP-APIGW-API-KEY`. 개발자센터 키(openapi.naver.com)는 HUB에서 인증되지 않는다. HUB 검색 한도는 같은 키의 검색 API 전체를
  합쳐 월 775,000건이고(검색 문서에는 하루 25,000회도 적혀 있다), 한시 무료 기간에는 월 한도에서 호출이 차단된다. 자체 한도는
  네 검색 합계 하루 24,000회·월 750,000회다. 콘솔(Application > 한도 및 알림)에서도 월·일 한도와 알림 대상을 같은 값 이하로 둔다.
  유료 전환 공지가 나오면 그 무료 한도로 apis.json을 바꾼다. 지역 검색은 전화번호를 빈 값으로 준다.
- Hot Pepper Gourmet: 이용 규약상 받은 정보는 24시간 안에 갱신하거나 캐시를 지워야 하고, 편집·가공할 수 없고, 표시할 때
  크레딧("Powered by ホットペッパーグルメ Webサービス", 사진은 "画像提供：ホットペッパー グルメ")을 붙여야 하며, 리크루트의 서면
  승낙 없이 API로 수입을 얻을 수 없다. 그래서 가게 id 연결만 `place_source_refs`(hotpepper)에 두고, 응답은
  `provider_records`에 받은 그대로 두며 `cache_hours`가 지난 행은 지운다. places·place_fact_claims에는 옮기지 않는다.
  상세 페이지(`urls.pc`)는 가게 공식 홈페이지가 아니라 수집 대상으로 잇지 않고, 평균 예산(`budget.average`)은 메뉴 가격이 아니다.
  기한이 지난 행은 수집 주기가 나라마다 작업보다 먼저 지운다(hotpepper 작업이 돌지 못한 날도). 갱신은 활성 장소의 가게만,
  한 실행에 `refresh_calls_per_run`번까지 하고, 응답에서 사라진 가게는 연결과 원문을 지운다. 이 원문을 서비스에 보여 주는
  쪽은 아직 없다. 보여 줄 때는 `fetched_at`이 기한 안인 행만, 크레딧과 함께 원문 그대로 쓴다.

## 장소 상태 (`place_web_status`)

| 상태 | 뜻 | 다음 시각 |
|---|---|---|
| PENDING | 처음 보는 장소(상태 행 없음 포함) | 바로 |
| CHANGED | 원천·이름·분류가 바뀜(`PlaceInvalidationJob`) | 바로 |
| URL_FOUND | 받을 후보 페이지가 남음 | 1시간 |
| QUOTA_WAIT | 검색 상한·쓸 공급자 없음으로 못 찾음 | 12시간 |
| TEMP_FAILED | 연결 페이지가 모두 일시 실패 | 1일 |
| NEEDS_MORE | 빠진 사실(`missing`: 영업시간·메뉴·입장료·사진)이 남음 | 7 → 30 → 90일(`attempts`) |
| COMPLETE | 원하는 사실을 모두 얻음 | 30일(갱신 확인) |

- 대기열(`queue.select_due`)은 다음 시각이 지난 장소를 일정 사용 → CHANGED → QUOTA_WAIT → PENDING → 일시 실패 → NEEDS_MORE →
  COMPLETE 순 가중치에 기다린 날짜(하루 2점, 최대 60)를 더해 고른다. 오래 밀린 장소도 결국 앞에 온다.
- 장소 처리를 마친 뒤에만 다음 시각을 미룬다. 도중에 멈추면 그 장소는 다음 실행이 다시 맡고, 받은 페이지는 `next_fetch_at`·
  조건부 요청으로 다시 받지 않는다. 같은 배치를 두 번 돌려도 끝난 장소(다음 시각이 미래)는 맡지 않는다.
- 빠진 사실만 다시 찾는다: 2차 검색은 그 사실 낱말만 붙이고, 하위 페이지는 빠진 사실의 안내 링크부터 따라간다.
- 일시 실패로 기존 사실·사진을 지우지 않는다. 바뀐 페이지는 그 페이지의 규칙 값을 바꾸고(같은 행 갱신), 사라진 사진은 BROKEN으로
  남겨 보여 주지 않는다. 임베딩은 이름·분류·보강 입력이 바뀐 장소만 다시 만든다(기존 지문 규칙).

## 받기·그리기 처리 방식

- 호스트마다 2초 간격(robots.txt 준수)이라, 받을 페이지를 호스트별 대기열(`run.HostQueue`)에 나눠 둔다. 한 호스트에는 한 번에 한
  요청만 보내고, 차례가 된 호스트 중 남은 페이지가 많은 호스트부터 작업 스레드에 준다. 스레드가 남의 호스트 차례를 기다리며 묶이지 않는다.
- 연결된 장소와의 일치 판정은 작업 스레드가 받은 직후에 한다. 어느 장소와도 확인되지 않을 페이지는 하위 페이지·사진을 더 받지 않는다.
  사진은 확인된 장소만 작업 스레드에서 확인하고, 30일 안에 확인한 사진은 다시 받지 않는다.
- 403·429를 받은 호스트는 다음 요청을 Retry-After(없으면 30초, 최대 10분)만큼 늦추고, 세 번 이어지면 그 실행에서 남은 페이지를 받지
  않는다(다음 실행이 다시 맡는다). 리다이렉트·하위 페이지·사진 요청이 늦춘 호스트에 닿으면 기다리지 않고 거부로 돌려준다.
- 검색으로 찾은 안내·공식 후보 중 판정 20건 이상에 확인 0건이거나, 50건 이상에 확인 5% 미만인 호스트(글 모음 블로그)는 받지 않는다.
  나라마다 따로 세고, 관광기관·참고 사이트와 원천이 준 주소는 세지 않는다. 이미 확인된 사실은 지우지 않는다.
- 스크립트로 그리는 페이지는 받기와 함께 브라우저 스레드 하나가 그린다. 본문 글이 나오면 읽고(networkidle까지 기다리지 않음),
  페이지마다 하위 요청 기한(23초)을 두며, 광고·접속 분석 요청과 문서·스크립트·데이터가 아닌 요청은 받지 않는다. 브라우저를 못 띄우거나
  그리지 못한 페이지는 연결 상태와 이전 사실을 그대로 두고 `structured.render_pending`으로 표시해 1·3·7·30일 뒤 다시 그린다. 접근 거부로
  요청을 늦춘 호스트는 그리지 않고 다음 재시도로 넘긴다.
- 공용 사진(Commons) 조회 결과는 장소마다 검색 결과 표에 남겨 180일 동안 다시 묻지 않는다.
- 실행 통계에 단계별 시간(`time.*`), HTTP 응답 시간 p50·p95·p99, 호스트 간격 대기, DNS 조회, DB 문장 수·시간, 작업 스레드 사용률
  (`time.fetch.worker_busy` ÷ `worker_capacity`), 렌더링 수·최대 시간을 남긴다.

## 실행 결과

나라마다 실행 전후를 같은 SQL(`cycle_metrics.snapshot`)로 재서 `batch_runs`의 `cycle:summary` 행과 `build/cycles/<코드>-<run>.json`에
남긴다: 전체 카탈로그 행 수, DB 장소·검색 대상·주소 확보·확인된 페이지·영업시간·사진·입장료·메뉴·홈페이지·전화·미임베딩,
실제 일정이 쓴 장소의 같은 수치, 상태별 대기·미룸 수(다음 실행 대상), 오늘 공급자별 요청·성공·실패·한도 소진, 반영 대기 장소,
보강 토큰·견적 비용(실제 청구는 공급처 콘솔), 웹 LLM 호출 수(항상 0).

## 로컬 실행

```bash
cd place-pipeline
export PLACE_DSN_KR=postgresql://... PLACE_DSN_JP=postgresql://...          # 설정 database.dsn_env
export PLACE_BATCH_JAVA_KR="java -jar shg-trip.jar --spring.profiles.active=batch ..."  # database.java_command_env
.venv/bin/python -m pipeline.cycle --country all                        # 주기가 된 작업만
.venv/bin/python -m pipeline.cycle --country JP --task crawl --force --places 200 --queries 100   # 검증용 상한
```

하루 한 번 cron·launchd로 `--country all`을 부르면 작업별 주기는 설정이 정한다. Phase 6에서 같은 명령을 운영 스케줄러
(EventBridge → Step Functions·ECS 작업)에 잇는다. 운영 환경 변경은 별도 승인 뒤에 한다.
