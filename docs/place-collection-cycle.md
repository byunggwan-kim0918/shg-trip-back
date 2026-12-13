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
| `sources`·`catalog` | 원천 스냅샷(Overture·FSQ·OSM·All The Places·Wikivoyage) 경로(`build/sources/`, 수집기 전용)와 전국 카탈로그 Parquet |
| `releases` | 원천별 새 판을 받을 범위: Overture `where`·`scope`, OSM Geofabrik `pbf_url`·`min_age`, FSQ `where`·`min_age`, ATP 거미 접미사, Wikidata `bbox`·`min_age` |
| `build` | 카탈로그 구축·동기화: 저장 정책(`policy`), OSM 위도 범위, DuckDB 메모리·스레드, DB 선정 기준(`db_select`·`db_outcomes`·`db_budget`), 동기화 모드(`sync_mode` report·apply), 실행당 적재 상한 |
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
| `releases` | 원천 새 판 확인 → 받기 → 검증 → 교체(`pipeline/releases.py`). Overture는 S3 릴리스 목록, OSM은 Geofabrik md5(지금 판이 30일 넘었을 때), FSQ는 토큰이 있고 30일 넘었을 때, ATP는 최신 실행 id로 새 판을 안다. 행 수가 20% 넘게 줄거나 읽던 열이 빠지면 바꾸지 않고, 바꾸면 직전 판을 `.prev`로 남긴다. ATP는 여행 업종 지점이 절반 넘는 거미만 남겨 새 브랜드가 자동으로 들어온다(`atp.TRAVEL_KINDS`). 받을 수 있는 호스트는 네 곳뿐이다 | 1일(새 판이 없으면 네트워크 확인만) |
| `catalog` | 판(`catalog.version`: 원천 판 + Wikidata 판정 목록 + 구축 규칙·코드 + 동기화 키를 뺀 `build` 설정)이 바뀌었을 때만 카탈로그를 새로 만든다(`pipeline/catalog.py`): 공통 후보 → 출처 간 연결·증거(Wikidata 포함) → 역할·등급 선별 → 풀 안 중복 병합 → OSM·위키보야주 근거 → 다시 선별 → 저장 정책(`build.policy`) → `build/catalog/<코드>/<판>/catalog/<코드>.parquet`(PlaceCatalog 계약 열 + 역할·등급, `build/catalog/serving/`이 나라별 current를 가리킨다)·`changes.parquet`(직전 판 대비 new·changed·dropped)·`pool.parquet`(원천 행 전부). Wikidata 지명 항목 자체인 행(이름이 항목 라벨과 같은 면·리·군 행)은 담지 않고, 섬·곶·국립공원·스키장 같은 방문지 분류는 남긴다. 실패하거나 직전 판보다 20% 넘게 줄면 직전 판이 그대로 current이고, 이미 만든 판으로 되돌아가면 current만 그 판으로 돌린다. current 말고 지난 판 2개만 남긴다. 수동 실행(`python -m pipeline.catalog`)은 나라 주기 잠금을 잡는다 | 1일(판이 그대로면 건너뜀) |
| `sync` | 카탈로그 → 장소 DB(`pipeline/sync.py`). DB 장소와 원천 행을 풀 안 병합과 같은 같은 장소 판정(`dedup.judge`: Wikidata 항목·전체 이름·별칭·주소·전화·고유 도메인·역할·분류·부속 표지)으로 견준다. 원천 id가 같거나 SAME이 유일하면 잇고(`place_source_refs`), REVIEW·PART_OF·SAME 둘 이상이면 보류(`holds-<시각>.parquet`, 넣지 않음), DB에 같은 장소가 없고 DB 선정 기준(`build.db_select`: `outcome`이면 `build.db_outcomes` 등급, `budget`이면 구축 단계의 예산 정책 `build.db_budget`(상한·역할 몫·여행지 반경)이 고른 행)에 드는 행만 새 장소로 넣는다. 한국 DB는 전국 운영 복사본이라 `outcome`, 일본 DB는 예산 정책으로 만들었으므로 `budget`이다. 지명도가 높은데 DB에서 같은 장소를 못 찾은 행은 놓친 중복일 수 있어 보류한다(실행당 `build.max_new_per_run`, 지역은 15km 안 기존 장소 지역이라 장소가 없는 새 나라의 첫 지역은 여행지 적재가 연다). 대표·구성원 행의 FSQ id를 이미 다른 장소(병합된 행 포함)가 쓰면 보류한다. 현지어 이름이 없어도 넣고 한국어 이름은 보강이 채운다. 대표 원천이 같은 장소는 카탈로그 값과 DB 값을 직접 견줘 다른 필드만 고치고(원천이 비운 값은 덮지 않음, 다시 돌려도 차이가 없으면 쓰지 않음), 원천에서 사라진 장소·폐업 후보는 기록만 한다. 넣은 장소는 보강·임베딩(apply)·웹 수집(대기열)이 이어 맡는다. 생성 중 카탈로그에서 승격한 장소도 판이 Wikidata와 견줬으면(`wikidata_checked`) 같은 배치 보강 대상이다. `build.sync_mode`가 `apply`가 아니면(기본 `report`) DB에 쓰지 않고 판정·보류·신규 대기량만 `report-<시각>.json`으로 남긴다. 수동 실행(`python -m pipeline.sync`)도 `--apply`를 줘야 쓰고 나라 주기 잠금을 잡는다. 판정 품질은 `bench/sync_eval.py`(판정별 층화 표본 → 판정을 숨긴 라벨 → 중복 적재 방지율·잘못된 제외율, 판정 기준과 실제 적재 기준을 함께)로 잰다 | 1일 |
| `snapshots` | 원천 스냅샷 판(매니페스트 지문)이 바뀌면 모든 장소를 그 판과 다시 맞춘다(네트워크 없음). 전화·OSM 영업시간 사실과 홈페이지 후보를 남기고, 새 주소가 생긴 장소는 URL_FOUND로 앞에 둔다. 2만 곳 묶음마다 커서(`batch_cursors snapshots:<코드>`). 판을 다 돌면 All The Places(CC0) 체인 지점 영업시간·전화를 브랜드+지점명·거리로 맞춰 남긴다(`atp.py`) | 1일(판이 그대로면 건너뜀) |
| `revalidate` | 판정 규칙 판(`revalidate.fingerprint`: subject 낱말표·판정 코드·호스트 표)이 바뀌면 확정한 검색·사이트 연결을 저장된 제목·발췌로 다시 판정한다. 제목 주체가 다른 대상·유형이면 거절하고 사유·판(`reject_reason`·`rules_version`)을 남긴다. 사실은 대체됨으로 둔다. 묶음 글은 후보로 내리고, 발췌로 확정할 수 없는 판정(제목에 이름 없음·주소 충돌)은 판정을 비워 다음 수집이 원문으로 다시 판정한다. 예전 판으로 거절한 연결도 지금 규칙으로 다시 보고, 거절 사유가 없어졌으면 다시 받게 한다. 받지 않는 종류로 바뀐 호스트(api_only)의 사실도 거둔다 | 1일(판이 그대로면 건너뜀) |
| `hotpepper` | 일본 음식점: 좌표 칸(반경 3km, 1,000곳 넘으면 넷으로 나눔) 목록으로 가게를 받아 이름·거리로 잇고, 이어 둔 가게를 20개씩 다시 받는다 | 12시간 |
| `crawl` | 증분 대기열에서 장소를 맡아 주소 모으기(원천·OSM·Wikidata) → 검색(빠진 사실만) → 받기·하위 페이지·렌더링 → 추출 → 장소 상태. 실행당 `limits.places_per_run`곳(2,000)이라 한 실행이 몇 시간 안에 끝나고, 다음 호출이 이어 맡는다 | 1시간 |
| `phones` | 전화번호 없는 장소를 공개 API에. 못 찾은 장소는 90일 뒤 다시 묻는다 | 1일 |
| `sites` | 전문 사이트 지역 목록. 지역 커서(`batch_cursors site:<이름>`)로 실행마다 limits.site_areas_per_run곳씩 이어서 돌아 한 바퀴에 약 일주일 | 일본 1일(300곳) |
| `apply` | 배치 jar: 사실·사진 반영, 공용 사진, 역할, 보강(LLM 배치), 임베딩. 반영한 장소에 `applied_at` | 1일 |

작업마다 배치 실행 이력 `batch_runs`(stage `cycle:<작업>`, `country`)에 RUNNING → SUCCESS·FAILED·SKIPPED를 남긴다. 주기가 지나지 않은 작업은 건너뛰고, FAILED는 다음
실행이 다시 돈다. 나라마다 advisory lock(`place-cycle:<코드>`)을 잡아 같은 나라를 두 프로세스가 함께 돌리지 않고, 잠금을 잡으면
남은 RUNNING(죽은 프로세스)을 FAILED로 닫는다. 한 작업·한 나라의 실패는 다음 작업·다른 나라를 멈추지 않는다.

## 검토한 장소 사실의 반영

`python -m pipeline.web.run --country JP --reviewed-facts-only`는 보관한 공식 관측이 대표 장소 한 곳에 연결되는지 보고한다.
격리 검증이나 승인된 적용에는 `--apply-reviewed-facts`를 함께 지정한다. 외부 요청은 없고 기존 국가 실행 잠금과
`place_fact_claims`를 사용한다. 다시 적용해도 같은 관측은 추가되지 않는다. 기존 웹 사실 반영 단계에서 정규 영업시간과 입장료를
선택한다. 공개 출처 URL, 관측 시각, 확인 방법은 카탈로그에 함께 보관된다. 이전 판의 확인 방법이나 관측 시각이 없는 근거는
승격 중 새 관측으로 확정하지 않는다.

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

### 2026-12-01 표본 검증

- 한국 수집 DB와 11월 30일 고정본 복원 DB의 장소 ID 280,670개가 일치한다(한국 217,723개). 일정 단계에서 찾지 못하는 장소 참조 1,837행은 두 복사본이 같다. 복구할 때 원래 DB에서 누락된 해외 장소를 같은 ID로 복원한 뒤 단계·대안·표지를 따로 대조한다.
- 한국 판 `44871c836833d814`의 원천 행은 Overture 527,658개, 카탈로그는 145,525개다. 음식 역할 93,366곳, 카페 분류 17,340곳이며 17개 시도 모두 두 종류가 있다. 일본 기존 전국 판은 Overture 3,002,283행과 FSQ 5,041,970행에서 1,154,099곳을 남겼다. 47개 도도부현 모두 음식과 카페가 있다. 비활성 대만 설정은 타이베이 표본 9,234곳만 검증했다.
- 한국 최종 report(451초)는 연결 20,735, 보류 7,150, 별개 117,640이다. 인계 당시 연결로 센 99행 가운데 97행은 FSQ ID 점유, 2행은 구성원 원천 연결 충돌로 보류됐다. 신규 후보 5,228곳 중 여서도는 서비스 지역이 없어 대기 5,227곳이다. 원천 판 차이는 신규 35·변경 2·탈락 422행, DB 삽입·변경·사라짐은 모두 0이다.
- 한국 블라인드 라벨 180개 기준 중복 방지 114/119, 신규 제외 10/57이다. 신규로 판정한 중복 5곳은 해변·해수욕장, 출판단지·출판도시, 영문·한글 공연장처럼 이름이 다르다. 신규 제외 10곳 중 6곳이 봇 이름 검토다. 일본 표본 180개는 중복 방지 87/87, 신규 제외 5/63이다. 일본의 신규 제외는 상위 시설 포함 3곳과 연락처 공유 2곳이다. 두 표본 모두 판정별로 나눠 뽑았으므로 전국 비율로 환산하지 않는다.
- 죽변항(423m)과 석룡산(935m)은 원래 한국 라벨에 연결 대상이 빠졌다. 두 곳 모두 TourAPI 장소의 이름과 Wikidata 항목이 일치하고 기존 원천 ID로 이어진다. 수원 화성은 구성원 원천이 가리키는 장소 1732036과 라벨의 1661434가 같은 성곽의 다른 DB 행이다. 원래 라벨과 장소 ID는 보존한다. 삼청공원은 같은 Wikidata 항목을 쓰는 공원과 산책로가 있어 보류한다.
- 이전 한국 판에서 빠진 422행 중 393행은 스웨덴어 지형 설명이 붙은 이름이다. 앞산·아미산처럼 OSM에도 있는 지형이 섞인다. 지형의 실재만으로 방문 근거를 확정할 수 없어 검토로 둔다. 지명 목록에는 경주읍성·왜관수도원·동래온천·주문진곶도 섞였다. 방문지 분류를 보존하도록 고친 뒤 같은 원천으로 구축한 표본에서는 네 곳이 복구됐고, 봉화군·부여군·삼성동·해남반도는 계속 제외됐다. 전국 판에는 Wikidata 지명 목록 갱신 후 반영된다.
- 일본 5만 곳은 일본 DB 예산 실험값이다. 61개 서비스 여행지의 최소 관문 조건을 유지하면서 저장 추정량을 5,040MB에서 217MB로 줄였지만, 초안 장소 보존은 94.2%에서 77.0%로, 소도시 조건 충족은 96.9%에서 18.1%로 줄었다. 다른 나라는 역할 몫과 여행지 하한을 별도로 검증한다. 예산 선정 열이 없는 일본 구판의 기존 report에는 새 예산이 적용되지 않았다.
- 대표·구성원 원천 ID가 서로 다른 DB 장소를 가리키면 보류한다. 동일 FSQ ID 점유와 승격 중 원천 ID 선점도 다시 확인한다. 기존 FSQ 장소의 대량 갱신은 후속 설계 9절을 따른다.

## 책임 경계

| 책임 | 위치 | 하지 않는 일 |
|---|---|---|
| 스케줄 | launchd(`place-pipeline/ops/launchd`) → `ops/bin/cycle.sh`·`ops.sh` | 작업 판단. 30분마다 부르기만 하고 무엇을 돌릴지는 cycle이 정한다 |
| 실행 관리 | `pipeline/cycle.py`: 주기·실패 백오프·나라 잠금(DB advisory + 파일)·실행 기록(`batch_runs`) | 수집·추출 규칙 |
| 원천 관리 | `pipeline/releases.py`: 새 판 확인·받기·무결성(md5·행 수·열)·교체 | 장소 매칭 |
| 카탈로그 구축 | `pipeline/catalog.py`: 원천 통합·동일성·선별·저장 정책·변경 목록(규칙은 candidates·evidence·selection·dedup·osm_link·storage_policy) | DB 쓰기 |
| DB 동기화 | `pipeline/sync.py`: 원천 id 연결(`place_source_refs`)·신규 적재·대표 원천 변경 반영·사라짐·중복 기록 | 비활성화·병합 |
| 수집·추출 | `pipeline/web/*`: 주소 모으기·검색·받기·그리기·규칙 추출(LLM 없음) | places 반영 |
| 검증 | `web/subject.py`·`revalidate.py`(연결 판정), `releases` 검증, `queue`(상태) | 값 쓰기 |
| DB 반영·보강 | 배치 jar(`PlaceWebFactJob`·보강·임베딩). 유료 단계는 `pipeline/llm_budget.py`가 예산 안에서만 켠다 | 수집 |
| 운영 점검 | `pipeline/ops.py`: 상태 문서·알림·Hot Pepper 원문 정리 | 수집·반영 |

## 갱신 주기 정책

| 대상 | 주기 | 어디서 정하나 |
|---|---|---|
| 스케줄러 호출 | 30분 | launchd `com.shgtrip.collect.<코드>` |
| 원천 새 판 확인 | 1일(Overture·ATP는 새 판일 때, OSM·FSQ·Wikidata는 지금 판이 30일 넘었을 때) | `cadence.releases`, `releases.<원천>.min_age` |
| 카탈로그·DB 동기화 | 원천 판이 바뀐 날(동기화는 매일 남은 신규를 이어 넣음) | `cadence.catalog`·`sync`, `build.max_new_per_run` |
| TourAPI·오픈데이터 | 한국 1일·일본 30일 | `cadence.sources`·`opendata` |
| 보강·임베딩 | 1일, 비용 상한 안에서 신규·변경·미처리 순 | `cadence.apply`, `apis.json llm_*` |
| 미확보 정보 수집 | 1시간마다 2,000곳 | `cadence.crawl`, `limits.places_per_run` |
| 영업시간·휴무·메뉴·가격 | 빠진 사실 7 → 30 → 90일, 확보한 장소 30일 | `refresh.needs_more`·`complete` |
| 페이지·사진 | 사실이 있는 페이지 30일, 그 밖 90일, 사진 30일 | `store.REFETCH_*`, 사진 확인 간격 |
| Hot Pepper 원문 | 12시간 갱신, 22시간 지나면 삭제 | `hotpepper.refresh_hours`, `ops.HOTPEPPER_KEEP_HOURS` |
| 운영 점검 | 30분 | launchd `com.shgtrip.collect.ops` |

대기열은 일정이 쓴 장소 → 원천·이름 변경 → 검색 한도 대기 → 처음 보는 장소(신규 적재 포함) → 일시 실패 → 빠진 사실 → 갱신 확인
순이고, 기다린 날짜만큼 앞당겨 오래 밀린 장소도 결국 맡는다. 비용 상한에 걸린 보강·임베딩 대상은 지우지 않고 다음 날 이어서 한다.

## 나라 추가

1. `countries/<코드>.json` 하나를 만든다. 원천 경로(`sources`), 받을 범위(`releases`), 구축 정책(`build`), 언어·시간대·통화,
   검색 공급자·낱말, 주기(`cadence`)를 적는다. 처음에는 `enabled: false`로 원천 받기·카탈로그만 확인한다.
2. 통화 규칙이 없으면 `pipeline/web/facts.py CURRENCIES`에 한 줄, 전문 사이트가 있으면 `pipeline/web/sites.py SITES`에 어댑터 하나를 더한다.
3. 장소 DB(`database.dsn_env`)와 배치 jar 명령(`java_command_env`)을 정하고, 지역 사전(destinations)을 채운 뒤 `enabled: true`와
   `build.max_new_per_run`을 켠다. 수집 엔진·원천 갱신·카탈로그·동기화 코드는 바꾸지 않는다.

`countries/TW.json`(타이베이 중심 범위, 비활성)이 1단계 설정의 예다. 원천 받기 → 카탈로그까지 엔진 수정 없이 돈다.

## 로컬 실행

```bash
cd place-pipeline
export PLACE_DSN_KR=postgresql://... PLACE_DSN_JP=postgresql://...          # 설정 database.dsn_env
export PLACE_BATCH_JAVA_KR="java -jar shg-trip.jar --spring.profiles.active=batch ..."  # database.java_command_env
.venv/bin/python -m pipeline.cycle --country all                        # 주기가 된 작업만
.venv/bin/python -m pipeline.cycle --country JP --task crawl --force --places 200 --queries 100   # 검증용 상한
```

주기가 짧은 작업(crawl 1시간)이 있어 스케줄러는 30분마다 나라별로 부른다. 앞 실행이 아직 돌고 있으면 나라 잠금으로 건너뛴다.
실행당 장소 수를 작게 두는 것은 긴 수집이 같은 나라의 다른 작업(Hot Pepper 12시간 갱신·반영)을 하루 넘게 막지 않게 하려는 것이다.
Phase 6에서 같은 명령을 운영 스케줄러(EventBridge → Step Functions·ECS 작업)에 잇는다. 운영 환경 변경은 별도 승인 뒤에 한다.

### 로컬 상시 실행(launchd)

원본은 `place-pipeline/ops/`(스크립트·launchd 템플릿·실행기 소스)에 있고 `ops/install.sh`가 `~/shg-collector`와 사용자 LaunchAgent로
설치한다. 내용이 바뀐 작업만 다시 올려 돌고 있는 수집을 끊지 않는다. Claude·터미널 세션과 상관없이 로그인 상태면 돈다.

| LaunchAgent | 하는 일 | 간격 |
|---|---|---|
| `com.shgtrip.collect.kr`·`.jp` | `cycle.sh <코드>`: Docker·DB·Valkey를 띄우고 확인한 뒤 `pipeline.cycle --country <코드>` | 30분, 로드할 때 바로 |
| `com.shgtrip.collect.ops` | `ops.sh`: Hot Pepper 원문 22시간 지난 행 삭제 → 상태 문서 `~/shg-collector/status.md` → 이상 알림 | 30분 |
| `com.shgtrip.collect.awake` | `caffeinate -i -s`로 유휴 잠자기 방지(전원 연결 중이면 시스템 잠자기도) | 상시 |

- 비밀값은 저장소 `.env`에서만 읽는다(`bin/env.sh`). 배치 jar는 `jar/current.jar`이고 `ops/update-jar.sh`가 main을 빌드해 바꾼다.
- launchd 작업은 `~/Documents` 접근이 막혀 있어 서명한 실행기 `~/shg-collector/shg-collector`(bin 아래 스크립트만 실행)를 거친다.
  `install.sh`는 실행기가 있으면 다시 만들지 않는다. 다시 만들면 macOS가 준 Documents 접근 허용이 풀려 다시 허용해야 한다.
- 잠자기·재부팅: 잠든 동안은 멈추고, 깨어나면 밀린 호출이 한 번 돈다. 끝나지 못한 작업은 잠금을 잡은 다음 실행이 FAILED로 닫고
  다시 돈다(장소 처리는 2,000곳 묶음 단위로 이어서). 같은 작업이 세 번 이어 중단되면 실패로 세어 백오프한다. 재부팅 뒤에는
  로그인하면 다시 돈다. 컨테이너는 `restart: unless-stopped`다. 덮개를 닫으면 외부 화면 없이는 잠든다.
- 멈춤 방지: 배치 jar는 26시간, 그리기 결과가 15분 없으면 남은 그리기를 버린다. 실패 재시도 간격은 끝난 시각부터 잰다.
- 로그는 `~/shg-collector/logs/cycle-<코드>-<날짜>.log`(30일)·`ops.log`, 실행 요약은 `place-pipeline/build/cycles/`와 `batch_runs`에 남는다.
- 멈추기: `launchctl bootout gui/$(id -u)/com.shgtrip.collect.<kr|jp|ops|awake>`, 다시 켜기: `place-pipeline/ops/install.sh`.

### 운영 점검

`python -m pipeline.ops status`(또는 `~/shg-collector/status.md`)가 한 화면에 보여 준다.

- 나라·작업별 마지막 실행·상태·소요·다음 실행·연속 실패·실패 원인
- 수집 대기 장소(상태별), 마지막 수집 성공, Hot Pepper 원문 행 수와 가장 오래된 나이
- 확보율(마지막 실행 뒤 전체·일정 장소의 영업시간·휴무·홈페이지·전화·사진·메뉴·입장료)
- 원천별 판과 받은 날
- 공급자별 오늘·이번 달 호출 수와 한도(Valkey), 유료 모델 오늘·이번 달 금액과 상한

알림(macOS 알림 센터, 같은 이상은 6시간에 한 번):
- 작업 3회 연속 실패
- 수집 성공 6시간 없음
- Hot Pepper 원문 24시간 도달
- 유료 모델 월 상한 80%
- Valkey·DB 못 읽음
- launchd 작업 빠짐
- 디스크 20GB 미만

### 유료 모델 비용 상한

보강(Haiku Batch)과 임베딩(OpenAI)은 `countries/apis.json`의 `llm_enrich`·`llm_embedding`(일간·월간 USD) 안에서만 돈다.
- 배치 jar를 부르기 전에 공용 Valkey 장부의 남은 금액으로 이번 보강 요청 수(`BATCH_ENRICH_MAX_REQUESTS`)를 정한다. 남은 금액으로 임베딩 대기를 다 못 하면 그날은 끈다.
- 돌린 뒤 로그의 실제 토큰·처리 수로 금액을 장부에 더한다.
- 장부를 못 읽으면 두 단계를 끈다.
- 요청 상한에 닿아 남은 보강 대상은 실패가 아니라 다음 날 예산으로 잇는다.
- 단가는 jar 견적(`EnrichEstimate`)과 같고 실제 청구는 공급처 콘솔이 기준이다.

### 평가 DB·Flyway·Phase 5 분리

- 수집은 워크트리 `shg-trip-back-identity`(main 기준 브랜치)와 평가 DB `trip_enrich_kr`(5432)·`trip_jp_enrich`(5544)만 쓴다.
  Phase 5 개발은 다른 작업 폴더와 DB를 쓴다. 원천 파일도 수집기 전용 `place-pipeline/build/sources/`에 둔다.
- 평가 DB의 Flyway 이력은 main과 같다(V76, 검증 켬). 수집 쪽은 마이그레이션을 만들지 않는다. 스키마가 필요하면 main에 먼저 넣고
  `update-jar.sh`로 jar를 바꾸면 다음 배치 jar 실행이 적용한다.
- 일정 생성 개발용 고정본은 `shg_trip/place-data-snapshots/<날짜>/`(pg_dump, Hot Pepper 원문 행 제외)다.

## 한국 TourAPI 호출 한도와 보고 모드

국문 `KorService2`는 2026-12-02 실응답에서 목록·변경 목록·키워드·소개·반복·공통·이미지·행사 8개 기능이 각각 한도 헤더 **100,000건**을 반환했다. 공급처 잔여 수는 기능별로 달랐다. 계정의 증액 만료일과 공급자 초기화 시각은 미확인이다. 증액 종료일이 확인된 경우에만 `BATCH_TOURAPI_RAISED_UNTIL`에 기록한다. 미설정 또는 종료일 경과 시 국문 합계 일 950건을 적용한다. 서버의 숫자형 초당 상한도 미확인이다. 공개 문서에는 개발계정 1,000건과 운영계정 증액 신청 방식이 나와 있다. [국문 관광정보](https://www.data.go.kr/data/15101578/openapi.do) · [무장애 여행정보](https://www.data.go.kr/data/15101897/openapi.do)

| 기능 | 수집 우선순위와 제한 |
|---|---|
| `areaBasedSyncList2` | 수정일과 다음 페이지 체크포인트를 사용한다. 실행당 검토 예산(기본 80건) 안에서 완료한 페이지까지만 apply 체크포인트를 옮긴다. 수정 시각이 달라진 장소와 미연결 콘텐츠를 보고한다. |
| `areaBasedList2` | 최신 수정 순으로 신규 후보를 발견한다. 실행당 최대 60페이지와 기존 지역·유형별 행 상한을 함께 적용한다. 일자별로 시작 지역을 순환한다. |
| `detailIntro2` · `detailInfo2` | 일정 참조 장소, 이번 변경 후보, 영업시간·요금 정보가 부족한 장소를 우선한다. 기본 실행 상한은 각각 200건과 120건이다. |
| `searchKeyword2` · `detailCommon2` | 미연결 장소 이름·동일성 확인과 공통정보 조회에 각각 80건·25건을 배정한다. 이름 역조회도 동일 장부를 사용한다. |
| `detailImage2` · `searchFestival2` | 이미지 추가 조회는 기본 0건이다. 행사는 독립 플래그가 있는 기존 apply 배치에서 실행한다. |
| `KorWithService2` | 별도 승인 기간(2026-12-02~2028-12-02)에 사용한다. 13개 기능의 실응답 한도 헤더는 1,000건이다. 서비스 합계 내부 상한은 일 950건과 기능별 950건 중 먼저 도달한 쪽을 적용한다. 실행당 검토 표본은 기본 50곳이다. `TOUR_API_ACCESSIBILITY_SERVICE_KEY`가 설정되지 않으면 같은 계정의 기존 관광공사 키를 사용한다. |

기본 여유분 5%를 빼면 승인 기간 중 국문 서비스 전체 상한은 95,000건이다. 한국 수집 설정에는 확인한 8개 기능을 반영했다. 확인된 기능별 설정이 없으면 950건을 내부 상한으로 둔다. 기능별 값은 `BATCH_TOURAPI_OPERATION_LIMITS=기능명=건수,기능명=건수`로 지정하며, 기능별 상한과 서비스 합계 중 먼저 도달한 쪽이 막는다. 종료일 이후에는 국문 전체에 기본 상한 950건을 적용한다. 초당 5회와 상세 동시 요청 2개는 서비스 공개 수치가 아닌 프로젝트 기본값이다. 공급자가 더 낮은 한도를 반환하면 잔여 헤더가 없어도 최소 한도를 장부 DB에 24시간 반영한다. 공급처 잔여가 여유분에 닿거나 소진 응답을 받으면 해당 기능을 중단하고, KST 날짜가 바뀌어도 최근 24시간 소진 신호를 존중한다. 초기화 시각을 모르는 국문 서비스는 과소 집계를 피하도록 KST 오늘과 어제의 사용량을 합쳐 예약을 제한한다. 속도 제한·서버 오류·타임아웃의 재시도도 전송 전에 다시 예약한다.

`api_call_usage`의 KST 날짜별 장부를 PostgreSQL 트랜잭션 잠금으로 갱신한다. AWS 자동 배치와 로컬 실행이 같은 키를 병행하면 같은 장부 DB와 한도 설정을 사용해야 합산 제한이 적용된다. 같은 배치의 중복 실행에는 기존 `BatchRunLock`을 쓴다. `provider_records`에 성공 응답을 기본 6시간, 목록 응답은 최대 1시간 재사용한다. 실제 변경을 apply할 때 이전 상세 캐시를 무효화하고, 24시간 지난 캐시는 다음 수집에서 정리한다.

Phase 5에 필요한 휴무·마지막 입장·입장료·주차·예약·관람 소요시간은 기존 `place_fact_claims` 계약을 사용한다. 단서가 달린 휴무, 해석할 수 없는 시각과 요금, 미확인 주차·접근성은 확인값으로 확정하지 않는다. 기존 웹 출처로 확인된 요금과 공식 사이트 영업시간을 보존한다. 출처·신뢰도 표기 및 일정 제약 적용 범위는 [Phase 5 인수인계](phase5-place-data-handoff-2026-12-02.md)에 정리되어 있다.

#### 일정의 장소 이용 제한

일정은 장소 ID에 붙은 유효한 place_fact_claims 행의 공식·관광기관·공개 데이터 근거를 읽는다.
confirmed 상태가 아닌 행, 출처가 충돌하는 행, 시설 일부에만 해당하는 조건은 장소 전체를 막는 근거로 사용하지 않는다.

| 필드 | 일정에 적용되는 값 |
| --- | --- |
| listing_status | status가 permanently_closed이면 영구 폐업으로 처리한다. temporarily_closed와 날짜가 붙은 closed는 from부터 through까지 적용한다. 영업 재개는 open 또는 reopened로 기록한다. |
| closure_period | 공식 출처의 from과 through에 해당하는 휴업 기간을 기록한다. |
| seasonal_hours | 시설 전체 관람인 regular_visit 또는 viewing_area 범위에 명시된 operating_months 또는 operating_period만 운영 기간 제한으로 본다. 월별 영업시각 표로 운영 가능 월을 추정하지 않는다. |
| lodging_type | 숙박 후보로 분류한 장소 자체(scope가 place)에 숙박 기능이 없다는 명확한 근거는 overnight_stay에 부울 값 false를 넣는다. 호텔의 부대시설 관련 문구는 호텔 전체에 적용하지 않는다. 시설명이 같다는 사유만으로 숙박 가능 여부를 판단하지 않는다. |
| access_requirements | audience에 public, airside, transit_passengers_only, private, members_only, staff_only, guests_only를 사용한다. 장소 전체에 적용되는 근거만 일반 공개 일정의 출입 제한으로 사용한다. 예약 정보만으로 보안구역 출입 자격을 추정하지 않는다. |
| reservation | required는 사전 확인에 필요한 정보다. available이 false이고 from과 through가 있는 날짜에는 새 예약을 전제로 일정에 넣지 않는다. 사용자가 지정해 둔 시간과 장소는 예약 가능 여부와 별도로 검사한다. |

날짜는 장소의 현지 날짜를 기준으로 하며 양 끝을 포함한다. 목록에서 빠졌다는 사실만으로 폐업 처리하지 않는다.
이미 저장된 일정의 장소 ID는 보존한다. 장소 후보와 저장 검증은 날짜가 알려진 공식 근거부터 적용한다.
기간이나 시설 범위가 명시된 휴업은 장소 전체를 카탈로그에서 제외하는 신호로 사용하지 않는다.
출입 조건은 기존 근거 레코드에 들어온 범위에서 적용한다. 운영 상태·입장 조건을 모든 장소에서 확보했다고 가정하지 않는다.


한국 수집 주기의 기존 `sources` 태스크는 국가 설정에서 최신 목록·변경 목록·공식 상세를 `report`로 조회한다. TourAPI만 분리해 볼 때 보고 전용 로컬 배치는 `BATCH_TOURAPI_REPORT_ONLY=true`와 기본 `BATCH_TOURAPI_MODE=report`를 사용한다. 조회할 기존 플래그(`BATCH_TOURAPI_ENABLED`, `BATCH_TOURAPI_SYNC_ENABLED`, `BATCH_TOURAPI_DETAIL_ENABLED`, `BATCH_TOURAPI_ACCESSIBILITY_ENABLED`)와 지역을 좁혀 실행한다. 보고에서는 후보 콘텐츠 ID·필드 집계·실제 요청량이 로그에 남고, 장소·사실·원천 연결·커서는 변경하지 않는다. 호출 장부와 단기 응답 캐시는 기록한다. `apply`는 동일성과 기존 대표 ID가 확인된 기록만 갱신한다. 목록의 신규 후보는 기존 카탈로그 승격 절차에서 승인한다. KR·JP·TW 카탈로그의 `build.sync_mode=report`는 이 설정과 독립적이다.


## 재생 결과를 이용한 장소 품질 보고

`python -m pipeline.cycle_metrics --country JP --quality --replay <재생결과.jsonl>`은 저장된 재생 결과의 장소를 읽기 전용으로 검사한다. `--itinerary-ids`로 공백 또는 줄로 구분한 ID를 추가할 수 있다. 범위를 주지 않으면 기존 일정에 사용된 장소와 최근 검색 후보를 중심으로 최대 200곳을 본다. `--quality-limit`은 최대 1,000이다.

보고는 폐업 근거와 활성 상태의 충돌, 거절된 웹페이지에서 남은 사실, 원천 누락과 동일·부속 검토, 식사 역할, 체류·입장료, 시설별 접근성, 시간과 숙박 정보를 표시한다. 섬 목록은 검증된 지역 키를 `--island-region`으로 준다. 본토라는 공식 근거가 있는 장소의 권역을 우선 검토하며 반경만으로 경계를 확정하지 않는다. 체크인·관람 소요시간은 기존 웹 원천의 숙박·방문지 문맥에서 추출하고 조건부·부분 영업시간은 정기 시간의 공백을 채운 것으로 집계하지 않는다.

`--reviewed-evidence`는 대상 country, `source_record_ref`(공급자:원천 ID), `field`, `source_kind`, `source_ref`, `value`를 가진 검토 행의 JSON 배열을 받는다. DB의 원천 ID와 일치하는 공공·공식 근거만 품질 보고에 합친다. 보고용 검토 근거는 [Phase 5 예시](../scripts/eval/fixtures/global-quality/phase5-reviewed-2026-12-02.json)와 같은 형태로 보관한다. 이 명령은 읽기 전용 DB 트랜잭션에서 실행된다. 결과의 `findings` 배열은 검토 순서를 제공하고, `processing_state`는 Wikidata 확인·AI 보강·임베딩을 분리해서 보여 준다.

격리 사본의 교정 결과, TourAPI 초기화 설정, AWS 전환·롤백 조건은 [글로벌 장소 수집 운영 전환 준비](place-collection-operations-readiness-2026-12-02.md)에 있다.

카탈로그 예산 선별을 쓰는 나라에는 기존 `db_budget.gateway_lodging` 아래 `max_transit_per_gateway`를 추가할 수 있다. 기본값은 0이며, 설정하면 도시 반경 밖의 여객 교통시설을 숙소와 별도의 관문별 몫으로 검토한다. 주차장 등 일반 교통 편의시설은 이 몫에 넣지 않는다. 국가 카탈로그의 `report` 모드와 적용 승인은 그대로다.

승격된 장소의 표준 보강·임베딩 배치를 사용한다. 승인된 카탈로그 동기화는 대표·원천 ID가 유일하게 확인되고 Wikidata 대조가 끝난 행만 확인 상태를 이어받는다. 새 카탈로그는 행별 `wikidata_checked`, 구형 카탈로그는 기존 매니페스트의 Wikidata 사용 표시를 사용한다. 검증되지 않은 매칭이나 다른 출처와 충돌하는 기존 Wikidata ID는 보류한다.
