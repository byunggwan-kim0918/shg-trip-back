# 글로벌 장소 수집 운영 전환 준비

2026-12-02 KST. 한국·일본·대만의 카탈로그 동기화는 report이며 운영 승인 전에는 현행 실행 정책을 적용한다.

## 격리 교정과 Phase 5 재생

이전 V91 비교본 trip_p5_cmp_115829_jp_enriched와 trip_p5_cmp_115829_kr_enriched에서 trip_p5_quality_jp_20261202, trip_p5_quality_kr_20261202를 분리했다. Phase 5의 고정 평가본과 이전 비교본은 계속 비교 입력으로 사용한다. [교정 스크립트](../scripts/eval/phase5-place-corrections-2026-12-02.py)는 기본 읽기 전용이며 --apply를 지정하면 명명된 로컬 사본에서만 원천 ID·이름·주소를 대조한 뒤 교정한다.

| 장소 | 확인 및 교정 |
|---|---|
| JP 42051 가나자와 미야코 호텔 | 주소 此花町6-10과 Overture 원천 ID cfbf8afb-1923-4e4d-8e50-648e14897e30을 확인했다. 운영사 연혁과 모회사 결산에서 2017년 영업 종료가 일치한다. active=false, deactivated_reason=policy로 신규 후보에서 제외하고 ID·원천·이력은 남겼다. 표본 DB에서 이 ID를 쓰는 기존 일정 스텝은 0개였다. [운영사 연혁](https://www.miyakohotels.ne.jp/company/history/) · [모회사 결산](https://www.kintetsu-g-hd.co.jp/ir/investor/data/20180522setumeikai_siryou.pdf#page=29) |
| KR 12182 인천공항 후보 | 서울 중구 주소와 인천 T1 공식 주소·좌표가 약 49km 어긋난다. 후보를 비활성화하고 활성 인천공항 4298 및 이를 참조하는 일정 스텝 3개를 보존했다. 12182의 실제 주체는 미확인이다. [공항 운영사](https://www.airport.kr/sites/ap_en/index.do) |
| KR 1809242 동대문디자인플라자 | 주변 음식점 페이지 4개의 연결을 거절하고 해당 사실은 폐기 이력으로 남겼다. 잘못 적용된 11:00–05:00을 서울시가 안내한 기본 10:00–20:00으로 갱신했다. 행사·전시·시설마다 운영시간이 다를 수 있다. [서울시 안내](https://culture.seoul.go.kr/en/night/sub/viewSpot/view.do?targetName=mainService&viewId=19) |
| JP 33417 이시가키 시마소바 본점 | 나하점의 연결과 사실을 철회했다. 공식 본점의 10:30–15:30, 18:00–21:30 및 목요일 점심만 영업을 기록했다. 15:00·21:00은 해당 서비스의 주문 마감이다. [이시가키 본점](https://www.shimasoba-yaeyama.jp/ishigaki) · [나하점](https://www.shimasoba-yaeyama.jp/naha) |
| JP 37673 겐로쿠엔 | 가나자와성 시설과 정원 영업시간을 분리했다. 잘못 적용된 개장시각·휴무를 제거하고 일반 성인 320 JPY, 동절기·하절기 시간과 입장 마감을 기록했다. 10월 중순 전환은 실제 일자로 남겼고 Phase 5의 월 단위 소비 경로에서 10월은 미확인이다. [이시카와현 시설 안내](https://shiro-niwa.pref.ishikawa.lg.jp/kenrokuen-garden/info.html) |
| JP 48137 고료카쿠 | 고정 09:00–18:00을 제거하고 해자 안쪽의 4–10월 05:00–19:00, 11–3월 05:00–18:00을 기록했다. 타워와 건물은 별도 범위다. [하코다테시 시설 목록](https://www.city.hakodate.hokkaido.jp/docs/2023122800080/file_contents/koen_renrakusaki_ichiran.pdf#page=1) |
| JP 15235 신세카이, 32744 기요미즈데라 | 구역에 잘못 적용된 교통 패스·투어 가격 및 사찰의 개장·행사 시각을 인용한 마지막 입장 근거를 각각 철회했다. 구역 일반 입장료와 사찰의 미검증 입장 마감은 미확인이다. [교통 패스](https://osaka-info.jp/information/ticket/travel-passes/) · [사찰 방문 안내](https://www.kiyomizudera.or.jp/access.php) |
| JP 49299 USJ 해피니스 카페 | 운영사 정규 메뉴를 확인해 CAFE에서 MEAL로 바꾸고 파크 소속을 유지했다. 미래 여행일의 영업·예약·가격은 미확인이다. [운영사 메뉴](https://www.usj.co.jp/web/ja/jp/restaurants/happiness-cafe) |
| JP 18498 분메이도 무사이토점, 53956 TUBE Sq | 공식 지점의 09:30–20:00 및 제1터미널 1층 숙소의 24시간 체크인을 각각 시설 범위로 기록했다. 여행일의 예외 운영과 객실 재고·요금은 미확인이다. [분메이도 지점](https://bunmeido.ne.jp/shops/) · [숙소 운영사](https://hotel-r9.jp/hotels/tubesq/) |

교정 전후 장소·원천 링크·이미지 행 수와 일정 스텝 ID별 장소 참조 지문, 대상 ID·주소·대표 연결 및 임베딩 지문을 비교했다. 저장점을 되돌린 뒤 원래 결과와 일치하는지 확인했고 같은 교정을 반복해 추가 쓰기가 0건임을 확인했다. policy 비활성 장소는 승격 중 원천 ID가 다시 매칭돼도 비활성을 유지한다. 검색·숙소 추천 후보 조회는 활성 장소로 제한한다.

같은 품질 보고의 표본은 일본 387곳, 한국 576곳이다. 최우선 검토 항목은 일본 2→0건, 한국 0→0건이다. 출처 충돌·동일성·역할 검토 항목은 일본 11→5건, 한국 23→22건이다. 한국은 DDP의 출처 충돌 1건이 해소됐지만 마지막 입장 근거가 미확인으로 전환돼 전체 검토 항목 수는 3,159건으로 같았다. 공항 오류는 표본 보고 수치와 별도로 ID·좌표·활성 상태를 검증했다.

Phase 5의 이전 오프라인 데이터 단독 비교는 같은 생성기·스키마를 썼다. 일본 rec 67/92→74/92, rec-local 64/92→71/92, 양쪽 HARD 4→3이었다. 한국 106/106과 HARD 0은 같았다. 최종 교정 사본의 여행 품질은 Phase 5에서 같은 생성기·질의·교통 추정으로 다시 측정한다. 알고리즘 고정 회귀 점수는 별도 기록이다.

다카야마 j0043은 터미널 내 숙소로 바뀐 뒤 첫날 이동 추정이 64→18분, 다음 날 다카야마 도착은 14:49→15:26으로 바뀌었고 정오에 닫는 시장을 놓쳤다. 장소 데이터는 시장 운영과 숙소 위치·체크인·재고 근거를 맡는다. 교통 데이터는 여행일의 다카야마행 첫 버스·철도·도보 연결과 운행일 근거를 맡는다. 생성기는 숙소 변경 뒤 다음 날 출발을 재계산하고 정오 전 도착할 대안을 선택하거나 불가능함을 설명한다.

## TourAPI 계정 한도

- 2026-12-02의 기존 실응답에서 국문 목록·변경 목록·검색·소개·반복·공통·이미지·행사 8개 기능이 100,000건 한도 헤더를 반환했다. 기능별 잔여가 달랐다. 승인 기간, 공급자 초기화 시간대·시각 및 숫자로 된 초당 한도는 미확인이다. 이번에 기존 API 연계 실험을 반복하지 않았다. [국문 TourAPI 공개 안내](https://www.data.go.kr/data/15101578/openapi.do)
- BATCH_TOURAPI_RAISED_UNTIL과 초기화 설정은 기본 공란이다. 종료일 미설정·경과 시 1,000건에서 5%를 남겨 국문 전체 950건을 상한으로 둔다. 초기화 미확인 시 KST 당일·전일 합계와 최근 24시간 소진을 본다. 기능별·공유 상한, 예약, 캐시, 낮은 공급자 관측치, 일시 소진 및 재시도 집계가 기존 DB 장부에 적용된다. 기본 초당 5회는 프로세스 단위다. 같은 키의 송신기를 여러 개 띄우기 전에 공유 속도 한도를 확인한다.
- 승인 화면이나 담당 기관 답변에서 계정·서비스·기능별 한도·시작/종료일·초기화 시각과 시간대를 확인한다. 유효 마지막 KST 날짜를 BATCH_TOURAPI_RAISED_UNTIL에 적는다. BATCH_TOURAPI_RAISED_DAILY_LIMIT=100000과 확인된 BATCH_TOURAPI_OPERATION_LIMITS를 지정하면 5% 여유를 둔 국문 공유 상한은 95,000건이다. 미확인 기능의 내부 상한은 950건이다. 확인된 초기화는 BATCH_TOURAPI_KOREAN_RESET_ZONE과 BATCH_TOURAPI_KOREAN_RESET_TIME에 IANA 시간대와 현지 시각을 함께 지정한다. 장부 날짜 산정 변경 시 같은 키의 기존 송신을 멈추고 최근 24시간 요청과 공급자 잔여를 정산한 뒤 한 초기화 경계에서 모든 실행기를 전환한다.
- 무장애는 별도 서비스·캐시·장부를 쓰며 내부 기본은 5% 여유를 둔 950건이다. [무장애 TourAPI 공개 안내](https://www.data.go.kr/data/15101897/openapi.do)

## 승격부터 검색까지

| 단계 | 현재 검증 |
|---|---|
| 카탈로그 → 승격 | pipeline.sync가 원천·대표 연결과 충돌을 확인한 뒤 승인된 후보를 PlaceCatalogPromoter로 보낸다. report에서 신규 후보는 쓰지 않는다. 일본 신규 평가 행 53954–53961 중 7개는 원천 연결이 확인됐고 8개 모두 그 평가본에서 AI 보강과 임베딩이 없다. 이름·별칭·관문 경로의 일부 노출을 관찰했다. |
| 승격 → AI 보강 | 승격이 PromotedPlaceEnricher.request를 호출한다. 선행 Wikidata 판단과 place_enrich_requests 상태로 대상과 중복을 확인한다. 로컬 공급자 테스트는 모의 응답을 썼다. 별도 세션의 비용 예약·전송 추적 변경과 Flyway는 독립적으로 검토해야 한다. |
| AI → 임베딩 → 검색 | 보강 뒤 기존 임베딩 작업으로 이어진다. 활성·벡터 조건을 충족해야 벡터 검색에 들어간다. 기존 승인된 한국 14곳의 실제 Anthropic/OpenAI 검증은 해당 시점·표본 범위다. 이번 유료 전송은 0건이다. 일본 신규 행의 공급자 실정산과 벡터 노출까지의 종단 실검증은 별도 승인 뒤에 진행한다. |

## AWS 전환 시 실행·복구 기록

| 항목 | 운영 설계 및 확인 절차 |
|---|---|
| 실행기와 설정 | Python 작업 디렉터리를 place-pipeline으로 두고 <code>python -m pipeline.cycle --country &lt;ISO&gt; --task &lt;task&gt;</code>를 실행한다. 읽기 전용 품질 점검은 <code>python -m pipeline.cycle_metrics --country &lt;ISO&gt; --quality</code>다. Java는 <code>java -jar shg-trip.jar --spring.profiles.active=batch</code>로 실행한다. 국가별 PLACE_DSN_&lt;ISO&gt;, PLACE_BATCH_JAVA_&lt;ISO&gt;, SPRING_DATASOURCE_URL, DB_USERNAME, DB_PASSWORD, Valkey 연결, 공급자 자격증명은 승인된 Secrets Manager에서 주입한다. 배치 프로필이 기본으로 trip DB를 가리키므로 URL을 명시적으로 고정한다. 이미지·jar 해시, 설정 판, DB 이름·Flyway 판과 카탈로그 판을 실행별로 남긴다. |
| 스케줄 | 30분마다 확인하고 기존 국가별 cadence를 쓴다. 현재 한국 원천 1일, 일본 오픈데이터 30일, 크롤 큐 1시간이다. 승인 후 EventBridge Scheduler → Step Functions → ECS RunTask를 후보로 둔다. 스케줄 전송 재시도와 태스크 실패를 각각 감시한다. 최초에는 한 국가·지정 작업·태스크 하나로 측정한다. [ECS 예약 작업](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/tasks-scheduled-eventbridge-scheduler.html) · [ECS RunTask.sync](https://docs.aws.amazon.com/step-functions/latest/dg/connect-ecs.html) |
| 쓰기·잠금 | build.sync_mode=report는 장소 동기화의 쓰기를 막는다. BATCH_TOURAPI_MODE=report에서도 호출 장부·캐시는 기록된다. cycle에는 상태 행·원문 정리나 유료 단계가 포함될 수 있으므로 최초에는 태스크와 플래그를 명시적으로 제한한다. 실제 반영·보강·임베딩·ANN 재구축은 승인 후 켠다. 나라별 PostgreSQL advisory lock place-cycle:&lt;ISO&gt;와 Java BatchRunLock을 재사용한다. 같은 키를 쓰는 태스크는 잠금과 장부를 공유한다. |
| 장부·체크포인트 | PostgreSQL api_call_usage와 provider_records의 공급자 한도·캐시, batch_runs, batch_cursors, 웹 상태·출처, place_enrich_requests, Valkey 일간·월간 장부를 사용한다. 유료 가동 전 장부 지속성, 동시 예약, 송신 후 중단·정산 지연, 장애 시 차단과 재실행을 합의된 스키마·이미지에서 검증한다. 예약·정산 성공 여부가 불명확하면 송신을 멈추고 접수 ID와 청구 내역을 대조한다. |
| 저장소 | 승인 후 원천·파생 Parquet과 보고서는 S3에 국가·공급자·판별 불변 키로 보관하고 서빙 버전은 매니페스트로 고정한다. 파일 잠금과 current 포인터를 쓰는 작업에는 실행별 작업 디스크 및 이전 판과 체크포인트의 명시적 전송 또는 지속 디스크가 필요하다. 빈 디스크에서 재개를 검증한다. RDS PostgreSQL/pgvector에 사실·참조·벡터를 남기고 공급자 원문은 계약별 보존 기간을 적용한다. [S3 버전 관리](https://docs.aws.amazon.com/AmazonS3/latest/userguide/Versioning.html) |
| 실패·롤백 | 연결 오류·한도 소진·장부 공백·장시간 RUNNING·새 판 행 급감을 국가/공급자별로 감시한다. 상태 불명 송신은 자동 재전송 대상에서 제외한다. 처리 중단 후 이미지·매니페스트를 마지막 확인 판으로 고정하고 신규 쓰기와 커서 유효성을 점검한다. DB는 별도 인스턴스의 PITR과 참조·장부 점검을 거쳐 승인된 절체로 복구한다. [RDS 시점 복구](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_PIT.html) |
| 자원 예상 | 로컬 카탈로그 디렉터리는 한국 약 110MB, 일본 약 675MB, 대만 표본 약 16MB, 공유 원천 캐시는 약 869MB였다. V91 DB 사본은 한국 약 1.67GB, 일본 약 525MB였다. 일본 구축의 DuckDB 메모리 한도는 8GB, 스레드는 2개다. 초기 산정은 보고·수집 1 vCPU·4GiB, 일본 구축 4 vCPU·16GiB·임시 40GiB, 태스크당 Java DB 풀 최대 10 연결이다. 승인된 시험에서 최대 RSS·임시 디스크·네트워크·행 처리량·DB 연결·p95를 실측해 조정한다. [Fargate 임시 저장소](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/fargate-task-storage.html) |

## 국가 확장 확인

공통 releases → catalog → sync → web/apply가 국가 코드·원천 범위·지역 사전·언어·시간대·통화·저장·요청 정책을 설정에서 받는다. 한국 TourAPI/무장애와 일본 전문 원천은 공급자별 연결부에서 처리한다. 대만 타이베이 표본 9,234곳은 같은 카탈로그에서 검증했고 대만 운영 스케줄은 비활성이다. 날짜변경선을 가로지르는 거리와 남반구 계절을 공통 정책 회귀에 포함했다. 복수 시간대·DST, 문자 정규화, 현지 화폐, 시설 범위·계절 관행과 데이터 가용성은 새 국가별 소규모 검증으로 확인한다.

## 전환을 막는 항목과 운영 이후 품질 관리

- **운영 전환 전.** 이번에 확인한 폐업·오연결·좌표 결함이 운영 후보본의 신규 일정에 들어가지 않도록 교정·재생을 검증한다. 수집 브랜치와 Phase 5의 V77–V79 이력을 대조해 이미 적용된 체크섬을 보존할 공통 마이그레이션 순서가 필요하다. 동일 이미지에서 격리된 AWS 시험을 승인받아 스케줄·중복 실행, 복구·롤백, 스토리지 재개를 검증해야 한다. 유료 자동 경로는 비용 예약·정산 통합과 일본 표본 실검증을 통과한 뒤 별도 승인으로 켠다.
- **증액 경로의 전환 조건.** 승인 기간과 초기화 근거가 없으면 950건 정책으로 격리 보고를 계속할 수 있다. 일 100,000건 증액 활용에는 해당 근거가 필요하다.
- **운영 이후 지속 개선.** 개별 시설 접근성, 메뉴·가격·특정 여행일 영업과 예약·재고, 드문 권역의 항만·별칭, 관람 소요시간·관문 숙소 커버리지는 근거가 쌓일 때 갱신한다. 미확인과 충돌은 표시와 자동 결정에서 구별한다. 오타루 기타이치 글라스 53960의 공지는 현재 매장 운영 10:00–18:00과 정상 기준 08:45–18:00을 함께 제시한다. 방문일의 예외를 확인할 때까지 현재 임시 시간을 영구 일정 규칙에 적용하지 않는다. [기타이치 운영사](https://kitaichiglass.co.jp/shoplist/)
