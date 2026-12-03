# Phase 5 인수인계: 장소 데이터를 일정 생성에 쓰는 법

Phase 4-B가 만든 장소 데이터의 위치, 값의 신뢰 수준, 일정 생성기가 지금 쓰는 것과 아직 쓰지 않는 것을 정리한다.
수집·갱신 방식은 `docs/place-collection-cycle.md`, 공급자별 이용 범위는 `docs/provider-usage.md`가 기준이다.

## 현재 확보량 (2026-11-30 평가 DB, 서비스에서 쓸 수 있는 값만)

| | 장소 | 영업시간 | 휴무 | 홈페이지 | 표시 가능한 사진 | 메뉴 | 입장료 무료 확인 / 유료 확인 | 전화 |
|---|---|---|---|---|---|---|---|---|
| 한국 전체 | 213,641 | 5,952 | 433 | 7,968 | 32,654 | 439 | 346 / 242 | 53,797 |
| 한국 일정(재생 평가 585곳) | 585 | 193 | 45 | 194 | 366 | 10 | 45 / 34 | 338 |
| 일본 전체 | 50,437 | 7,820 | 4,423 | 10,829 | 11,146 | 1,671 | 429 / 1,022 | 36,903 |
| 일본 일정(383곳) | 383 | 155 | 91 | 185 | 183 | 36 | 11 / 44 | 311 |

`python -m pipeline.cycle_metrics --country <코드> [--itinerary-ids <파일>]`이 같은 기준으로 다시 잰다.
- 평가 DB는 자동 수집이 계속 바꾼다. 개발·평가는 고정본 `shg_trip/place-data-snapshots/<날짜>/`(pg_dump, README에 복원법)을 별도 DB로
  복원해 쓴다. 최신 상태·확보율은 `~/shg-collector/status.md`다.
- "일정 장소"는 운영에서는 `itinerary_steps`가 참조한 장소다. 평가 DB에서는 재생 평가에 쓴 장소 목록 파일을 쓴다.
- 두 집합은 서로 다르다. 수집 대기열은 `itinerary_steps`를 먼저 맡는다.

## 장소 연결 판정 품질

- 검색으로 찾은 페이지는 `pipeline/web/subject.py`가 페이지 주체를 다시 본다(딸린 시설·주변 업체·행사·유형·지역·묶음 글).
- 라벨 표본 207건의 독립 검증 정확도는 0.86이다. 정상 연결의 94%를 유지한다.
- 남은 오연결은 제목만으로 가릴 수 없는 경우다. Phase 5에서 사실을 쓸 때 출처 수준이 LISTING인 값은 참고값으로만 쓴다.

## 값의 세 가지 상태

모든 필드는 **확인값 · 추정값 · 미확인** 중 하나다. 생성기와 화면은 이 셋을 섞지 않는다.

| 필드 | 확인값 | 추정값 | 미확인 |
|---|---|---|---|
| 영업시간·휴무 | `places.opening_hours_source` ∈ official(관광공사)·site·tourism. 응답의 `hoursConfirmed` | reference·listing 출처, 출처 없는 기존 값 | `opening_hours` 비어 있음 |
| 입장료 | `admission_fee_source`가 있는 값. 0이면 확인된 무료 | `admission_fee_source`가 NULL인 값(보강 추정). **출처 없는 0은 무료가 아니다** | 둘 다 없음 |
| 식사 예산·메뉴 가격 | `place_fact_claims` field menu·price_range, source_kind OFFICIAL·TOURISM·OPEN_DATA·REFERENCE | `places.price_level` | 없음 |
| 사진 | `place_images` status OK, usage SERVE(자유 라이선스·공공누리), 또는 PREVIEW(공식 사이트 공유 이미지) | | `image_url`만 있고 확인 안 됨 |
| 홈페이지·전화 | `website_url`·`phone`(출처별 사실 중 가장 높은 수준) | | 없음 |

사실 하나하나는 `place_fact_claims`에 있다.
- 출처 수준: `source_kind` OFFICIAL > TOURISM > OPEN_DATA > REFERENCE > LISTING
- 출처 주소: `source_ref`
- 관측 시각: `observed_at`
- 낡은 값·일부 요일만: `value.stale`·`value.partial`

`superseded_at`이 있는 행은 쓰지 않는다. 오연결 재검증으로 거둔 사실도 이렇게 남아 있어 되돌릴 수 있다.

## 지금 생성기가 쓰는 것

장소 사실은 `PlaceFactsReader` 한 곳에서 읽는다. `place_facts`(보강 배치)와 `place_fact_claims`(웹·관광기관)를 함께 읽고, `VisitFactsParser`가 필드마다 값 하나와 확인 수준을 고른다.

- **고르는 규칙**
  - 출처 수준이 가장 높은 값을 쓰고, 수준이 같으면 최근 관측을 쓴다.
  - 확인값(CONFIRMED)은 공식·관광기관·공개 데이터 출처이면서 낡지 않고(`stale`·`partial`·`seasonal` 아님), 같은 수준의 다른 출처와 값이 엇갈리지 않는 것이다.
  - 넓은 장소(마을·먹거리 골목·큰 절)에는 안에 있는 가게·시설 페이지의 사실이 함께 붙어 엇갈리므로 추정값이 된다.
  - `places.admission_fee`도 같은 순위표의 사실로 경쟁한다. 출처 site·tourism은 그 수준을 쓰고, 출처가 없으면 관광공사 원문(`attributes.official.usefee`)을 다시 읽은 값과 같을 때만 관광기관 값이다. 그 밖의 출처 없는 0원은 미확인이다.
- **입장료**: `CostEstimator`가 금액과 근거(`CostBasis` CONFIRMED·ESTIMATED·UNKNOWN)를 함께 낸다.
  - 미확인 입장료는 0원으로 두지 않는다. 금액을 비우고 합계(`costSummary.unknownPlaceCosts`)에서 따로 센다.
  - 야외(공원·해변 등)·거리·시장은 입장료가 없는 곳이라 0원 추정이다.
  - 근거는 `itinerary_steps.cost_basis`·`alternative_options.cost_basis`(V78)에 저장한다.
- **마지막 입장**: 확인값이면서 아래 조건을 모두 만족할 때만 도착 시각 상한이다(`DayTiming.lastEntryOn`, 짓기와 검사가 같은 판정을 쓴다).
  - 개장보다 1시간 넘게 늦다(개장을 모르면 정오 이후).
  - 그날 영업이 마지막 입장보다 늦게 시작하지 않는다.
  - 추정값은 화면 안내로만 쓴다.
- **휴무**: 확인된 웹 휴무만 보강 배치 휴무보다 앞선다. 추정 웹 휴무는 짓기·검사에 쓰지 않는다. 영업시간 글이 있으면 그 글이 휴무 판정의 기준이다.
- **식사 비용**: 메뉴 가격 중앙값(한 끼 범위 2,000~150,000원, 연도처럼 읽힌 값 제외)이나 가격대 가운데 값을 추정으로 쓰고, 없으면 기본값이다.
- **화면**:
  - 스텝·대안 장소 응답의 `facts`(입장료·마지막 입장·휴무·예약·식사 가격·출처)와 `hoursConfirmed`·`websiteUrl`·`phone`
  - 장소 상세 `GET /api/places/{id}`의 `facts`

## 품질 측정

`scripts/eval/facts-check.py --db <스냅샷 DB> <재생 출력 폴더>…`는 같은 DB의 사실로 재생 일정을 채점한다. 생성기와 같은 출처 규칙을 쓴다.
- 미확인 입장료를 무료로 센 관광지
- 확정 마지막 입장 위반
- 확정 휴무일 방문
- 장소 비용 근거 분포
- HARD·SOFT·요구 반영

| 고정 스냅샷 2026-11-30(재생 한국 51·일본 45) | 한국 전 → 후 | 일본 전 → 후 |
|---|---|---|
| 미확인 입장료를 무료로 센 관광지 | 139 → 0 | 61 → 0 |
| 확정 마지막 입장 위반 | 0 → 0 | 8 → 0 |
| HARD 일정 | 4 → 3 | 5 → 5 |
| 요구 반영 | 105/106 → 106/106 | 60/92 → 60/92 |

남은 확정 휴무일 방문 1건(국립지도박물관)은 같은 관광기관 출처가 월요일 영업과 월요일 휴무를 함께 적은 데이터 모순이다.

## 남은 과제

- **예약·주차**(`reservation`·`parking`): 예약 필요는 화면에 보인다. 주차는 아직 쓰지 않는다. 교통수단이 자동차일 때 주차 정보를 쓴다.
- **식사 예산 조건**: 식사 추정 비용을 사용자 예산 조건(가격대 고르기)에 쓰는 것은 일정 최적화 단계에서 한다.

## 쓰면 안 되는 것

- **Hot Pepper 응답**(`provider_records`): 일정 생성·최적화에 쓰지 않는다(가공 금지). 화면 표시도 리크루트 확인 전에는 하지 않는다.
- **24시간 지난 공급자 원문**: 읽는 쪽은 `provider_records_fresh`만 쓴다.
- **출처 없는 입장료 0원을 확인된 무료로 쓰는 것**
- **`stale` 값을 확인값으로 쓰는 것**: OSM 확인 날짜가 오래된 영업시간이 여기에 해당한다.

## API 호환성

- 엔드포인트는 바뀌지 않았다. 응답에는 필드만 더했다.
  - 장소 상세 `PlaceResponse`: `websiteUrl`·`phone`·`images`·`facts`
  - 일정 장소: `hoursConfirmed`·`websiteUrl`·`phone`·`facts`
  - 스텝·대안: `costBasis`
  - 비용 합계: `unknownPlaceCosts`·`placeConfirmed`, 일자별 `unknownPlaceCosts`
- 근거를 기록하기 전 일정은 `costBasis`가 null이다. 화면은 금액이 있을 때만 추정으로 보인다.
- `hoursConfirmed`는 관광공사 원문뿐 아니라 장소 공식 사이트·관광기관 페이지 출처도 확인값으로 본다.
  - 화면의 "미확인" 표시가 그만큼 줄어든다.

## 운영 반영 전 확인할 것

- 마이그레이션 V74(웹 사실 표)·V75(공급자 원문)·V76(거절 사유·Hot Pepper 기한 뷰)·V77(비회원)·V78(비용 근거 열)이 운영에 적용됐는지 배포 전에 `flyway_schema_history`로 확인한다.
  - `places` 엔터티가 V74 컬럼을 검증하므로 배포 순서는 마이그레이션 → 배치 jar → 웹 서버다.
- 수집 주기는 하루 두 번 이상 돌려야 Hot Pepper 12시간 갱신이 지켜진다. 노트북이 아니라 상시 실행 환경(ECS 예약 작업)에서 돌린다.
- NAVER API HUB 콘솔(Application > 한도 및 알림)에 월·일 한도와 알림 대상을 둔다.
- 수집 파이프라인과 웹 서버가 같은 DB를 써야 `ProviderRecordPurgeJob`이 Hot Pepper 원문을 지운다.
