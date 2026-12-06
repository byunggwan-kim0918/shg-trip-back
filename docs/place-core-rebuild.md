# 국가별 핵심 장소 재구축

PostgreSQL의 관리 지표는 국가별 활성 대표 장소 평균 50,000곳이다. 공통 기본 목표와 검증용 국가별 목표는
`place-pipeline/countries/core-targets.json`에 둔다. 한국 100,000곳은 여행지·역할 커버리지를 대조하기 위한 검증용
목표다. 대만과 베트남은 30,000곳과 25,000곳을 검증용 목표로 두고, 검증된 공급량이 적으면 적은 수로 남긴다.
위시리스트·일정·대안·커버가 참조한 유효 대표 장소와 지역별 적격 공항·철도역·여객항 대표는 목표를 넘더라도 남긴다.

## 선별과 카탈로그

기존 동일성 판정의 대표 ID를 기본 단위로 쓴다. 발표된 폐업, 장소 단위 격리, 좌표 오류를 먼저 거른다.
기존 이용 흔적, 공식 영업시간과 여행 사실, Wikidata, 평가 수, 주소와 원천 누락을 비교한다. 지역과 역할별
최소 후보를 우선 고려하고 같은 지역·역할 안에서 원천별로 검토할 기회를 준다. 추천 제외 역할은 기존 참조를
보존하는 경우에만 핵심에 남길 수 있다.

선정 여부와 관계없이 PostgreSQL의 유효 대표 행과 기존 국가 Parquet를 합친다. 원천 ID가 겹치는 경우 기존 대표의 상태를 적용한다.
국가별 파일과 매니페스트를 새 버전에 남긴다. 위치·다국어 이름·별칭·원천 ID·기존 벡터를 검색용 계약에 맞춰 보관한다.
선정 여부는 `in_postgres_core`, 계획에는 장소별 선정·제외와 근거를 `selection.csv`에 기록한다.
공식·관광기관·지자체의 유효한 구조화 근거와 기존 입력 지문을 보관한다. 공급자 원문 응답은 내보내지 않는다.
확인된 폐업과 장소 단위 격리는 기존 카탈로그에 같은 원천 ID가 있어도 제외한다. 증거 없이 이름이나 좌표만으로
두 행을 합치지 않는다. 아직 정식 전국 원천이 없는 시험판은 별도로 표시한다.

일정에 필요한 곳은 기존 `PlaceCatalogPromoter`가 찾는다. 참조나 사실이 남아 PostgreSQL에 보존한 장소는 원래
ID로 다시 활성화하고, 물리 이관된 장소는 기존 신규 승격·보강 경로를 탄다. 장소 자체가 정책으로 격리된 경우는
재활성화하지 않는다. 정기 재선별이 활성 대표 목표를 관리하므로 필수 장소 요청에 고정 상한을 적용하지 않는다.

앱과 Python 동기화는 원천 대표 및 구성원 ID의 공통 트랜잭션 잠금을 잡는다. `build.max_new_per_run`은 배치 한 번의
신규 승격 수를 관리한다. 배치의 `build.enqueue_promoted`를 켜면 신규 승격 트랜잭션에서 기존 보강 대기열에 등록한다.
현재 `report`에서는 DB 승격과 대기열 등록을 건너뛴다. 읽기 전용 `core_review`는 기존 `pipeline.cycle`에 연결된다.
한국·일본 설정에는 7일 주기를 두고 실행 결과에 선별 목록, 규칙 해시와 설정 해시를 남긴다.

중국·대만·베트남은 고정된 Overture 전국 원천과 GeoNames 덤프를 같은 카탈로그 경로로 처리한다.
신규 원천에서 운영 상태를 확인하거나 기존 장소와 겹치는지 판단할 때 출처 근거를 사용한다. `scripts/eval/place-catalog-identity.py`는
전체 Parquet에서 이름·분류·근거리 조건을 함께 만족하는 교차 원천 쌍을 검토 후보로 집계한다. 이 집계는 서비스 목록을 수정하지 않는다.

## 로컬 실행

기본은 읽기 전용이다. `PLACE_CORE_DSN`은 환경에서 주입한다. 접속 문자열과 사용자 데이터는 매니페스트에 쓰지 않는다.

```bash
python -m pipeline.core_rebuild --country KR --catalog <국가-입력.parquet> --catalog-scope national_sources --out <새-버전>
```

물리 이관을 평가할 때는 원본에서 복제한 로컬 `trip_core_rebuild_*`에만 Flyway V95를 적용한 후
`--apply-isolated --compact-isolated`를 추가한다. 직접 FK, 장소 ID 참조, 기존 일정·찜이 있는 행을 보호한다.
다른 참조가 없는 장소는 장소 행과 수집 작업 상태를 복구용 CSV gzip에 저장한 뒤 제거한다.
장소에 연결된 원천·사실·이미지가 남아 있으면 PostgreSQL에서 일반 추천에 쓰지 않는 상태로 보존한다.
복구 파일은 선별 성능 측정용 조회 묶음 밖에 보관한다. 운영 롤백은 백업 복구로 연습하고,
선택 복구 시에는 복구 파일에서 장소 행을 먼저 검증해 기존 ID로 적재한 뒤 수집 작업 상태를 복구한다.

명시적 ID를 사용해 복원했으면 승격 전에 `python -m pipeline.place_sequence`로 다음 ID를 확인한다.
같은 도구의 `--apply-isolated`는 로컬 시험 DB에서만 테이블 잠금과 함께 시퀀스를 앞으로 정렬한다.
운영 전환에서는 쓰기 작업을 드레인한 뒤 복원 담당이 할당기까지 검증한 상태에서 쓰기 창을 연다.
배치 카탈로그 승격은 허용된 FSQ ID 충돌만 건너뛰며 기본키 충돌은 오류로 기록한다.

## 검증된 보강·임베딩 이관

`./gradlew --max-workers=1 placeDerivedTransfer --args='CN,TW,VN'`으로 두 로컬 사본을 읽기 전용으로 대조한다.
`PLACE_TRANSFER_SOURCE_JDBC`, `PLACE_TRANSFER_TARGET_JDBC`, `PLACE_TRANSFER_DB_USER`, `PLACE_TRANSFER_DB_PASSWORD`를
실행 환경에서 주입한다. 대상 DB 이름은 `trip_core_rebuild_*` 형식을 사용한다.

실제 시험 쓰기는 `--apply-isolated`와 `PLACE_TRANSFER_PROOF_FILE`, `PLACE_TRANSFER_PROOF_SHA256`이 필요하다.
증빙은 `sourceDatabase`와 장소 ID별 `places` 객체를 가진 JSON으로 전달한다. 각 행에는 추적 가능한 근거를 확인한
`enrichInputFp`, `enrichModel`, `embeddingTextFp`, `embeddingModel`만 기록한다. 현재 설정을 기준으로
`PLACE_TRANSFER_ENRICH_MODEL`과 일치하는 보강 모델, `text-embedding-3-small`의 유효 768차 벡터를 각각 검증한다.
과거 행의 지문과 모델 기록이 없으면 새로운 지문만 계산해서 보강이나 벡터를 인증할 수 없다.
원천 ID가 충돌하거나 대표 위치가 크게 다르면 보류한다. 기존 대상 보강, 유효 벡터와 기존 입장료는 보존한다.

레거시 월간 배치는 정지 상태로 둔다. Foursquare 직접 시딩 또는 TourAPI `apply` 요청은 별도 레거시 쓰기 승인 설정이
없는 경우 실행 전에 실패한다. 신규 자동 유입은 카탈로그의 공통 승격 경로를 사용한다.

## AWS report 전달

인프라 실행기의 기존 국가별 `pin.json`과 `catalog.tar`를 사용한다. 읽기 전용 선별 실행의 결과를
`python -m pipeline.core_report_bundle --artifact <읽기-전용-결과> --applied <재적재-결과> --pin <pin.json> --bundle <catalog.tar> --out <정책-폴더>`
로 포장한다. 새 전체판을 고정할 때는 같은 모듈의 `--prepare-source <기존-원천-판>`으로 기존 풀·증분 계약을 채운 뒤
인프라의 기존 `pin`과 `pack`을 순서대로 실행한다. 출력 해시 및 정책 경로를 기존 `report_job.py`에 넘긴다.
계약의 `PASS`는 고정판 일치,
읽기 전용 계획과 카탈로그 무결성을 나타낸다. 검색과 일정 재생 결과는 별도 운영 전환 관문이다.
운영 전환 전에 실제 일정·찜·리뷰·원천의 참조 범위를 확인하고, 전체 복구 및 운영 동급 물리 용량·검색 성능을 검증한다.
