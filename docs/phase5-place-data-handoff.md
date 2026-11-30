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

- **영업시간·휴무**: `places.opening_hours` 글과 `place_facts` 휴무 요일(`PlaceFactsReader`)을 쓴다. 반영 단계(`PlaceWebFactJob`)가 휴무일을 영업시간 글에 합친다.
- **입장료**: `CostEstimator`가 출처와 상관없이 `admission_fee`를 비용 추정에 쓴다. 비용 합계에는 괜찮지만 "무료"라고 안내하면 안 된다.
- **사진·홈페이지·전화**: `PlaceResponse`(`images`·`websiteUrl`·`phone`·`hoursConfirmed`)로 화면에 나간다.

## 아직 쓰지 않는 것 (Phase 5 과제)

1. **입장료 상태**: 후보(`PlaceCandidate`)와 응답에 확인·추정·미확인 상태를 싣는다. 비용 합계는 추정값까지 쓰되, 화면 문구는 확인된 값만 "무료/○원"으로 적는다.
2. **마지막 입장**(`last_entry`): 사실은 있지만 `DayBuilder`가 보지 않는다. 도착 시각 상한으로 쓴다.
3. **휴무일 구조값**(`closed_days`의 `days`·`irregular`·`none`): 지금은 영업시간 글에 합쳐 다시 읽는다. 구조값을 직접 읽으면 해석 오차가 사라진다.
4. **식사 예산·메뉴 가격**: `price_range`·`menu` 사실을 끼니 비용과 사용자 예산 조건에 쓴다. 출처 없는 `price_level`은 추정값이다.
5. **출처·최신성 표시**: 장소 상세 응답에 사실별 출처 수준·주소·관측일을 싣고, 화면은 확인값·참고값을 구분해 보여 준다. 디자인 개편은 하지 않는다.
6. **예약·주차**(`reservation`·`parking`): 사실은 있다. 교통수단이 자동차일 때 주차 정보를 쓴다.

## 쓰면 안 되는 것

- **Hot Pepper 응답**(`provider_records`): 일정 생성·최적화에 쓰지 않는다(가공 금지). 화면 표시도 리크루트 확인 전에는 하지 않는다.
- **24시간 지난 공급자 원문**: 읽는 쪽은 `provider_records_fresh`만 쓴다.
- **출처 없는 입장료 0원을 확인된 무료로 쓰는 것**
- **`stale` 값을 확인값으로 쓰는 것**: OSM 확인 날짜가 오래된 영업시간이 여기에 해당한다.

## 백엔드 변경 후보

| 변경 | 위치 |
|---|---|
| 사실 읽기: 장소 id 목록 → 필드별 가장 높은 수준의 사실·상태 | `PlaceFactsReader` 옆 새 리더(`place_fact_claims`) |
| 후보·응답에 입장료 상태, 마지막 입장, 예산 | `PlaceCandidate`·`PlaceResponse` |
| 하루 배치에서 마지막 입장·휴무 구조값 반영 | `DayBuilder`·`ItineraryRules` |
| 장소 상세에 출처 목록 | `GET /api/places/{id}` |

## 프론트엔드 변경 후보 (기능만)

- 장소 상세: 확인값·참고값 표시, 출처 링크, 사진 크레딧
- 일정 카드: 입장료 "확인된 무료"와 "추정"을 구분한 문구, 마지막 입장 시각

## API 호환성

- 엔드포인트는 바뀌지 않았다.
- `PlaceResponse`에는 필드만 더했다(`websiteUrl`·`phone`·`images`). 기존 필드 이름과 형식은 그대로다.
- `hoursConfirmed`는 관광공사 원문뿐 아니라 장소 공식 사이트·관광기관 페이지 출처도 확인값으로 본다.
  - 화면의 "미확인" 표시가 그만큼 줄어든다.

## 운영 반영 전 확인할 것

- 마이그레이션 V74(웹 사실 표)·V75(공급자 원문)·V76(거절 사유·Hot Pepper 기한 뷰)은 아직 운영에 없다.
  - `places` 엔터티가 V74 컬럼을 검증하므로 배포 순서는 마이그레이션 → 배치 jar → 웹 서버다.
- 수집 주기는 하루 두 번 이상 돌려야 Hot Pepper 12시간 갱신이 지켜진다. 노트북이 아니라 상시 실행 환경(ECS 예약 작업)에서 돌린다.
- NAVER API HUB 콘솔(Application > 한도 및 알림)에 월·일 한도와 알림 대상을 둔다.
- 수집 파이프라인과 웹 서버가 같은 DB를 써야 `ProviderRecordPurgeJob`이 Hot Pepper 원문을 지운다.
