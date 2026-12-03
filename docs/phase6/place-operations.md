# 장소 파이프라인 6-B~D 실행 경계와 인계 · 2026-12-03

운영 루트에는 파일을 추가하지 않았다. report-runtime.tf.example과 report-schedules.tf.example을 함께
검토용 루트에 복사한다. 기존 pilot.tf.example의 VPC 엔드포인트는 이 변경의 대상에서 제외한다.
report.tftest.hcl.example은 모의 공급자용이다. 운영 백엔드와 분리된 복사본과 국가 설정을 사용한다.
실제 운영 plan으로 리소스 교체·삭제 여부를 아직 확인하지 않았다. 자동 apply 경로와 이미지 배포는 별도 승인 대상이다.

- 기존 cluster, private subnet, app 보안 그룹, batch ECR, S3, SNS를 참조한다. 국가마다 Scheduler, Standard
  Step Functions, ECS 작업 정의, 실행·태스크·워크플로·예약 역할 4개, 로그 그룹과 실패 경보를 제안한다.
  허용 목록은 비어 있고 예약은 DISABLED다. ARM64 1 vCPU, 4 GiB, 기본 임시 디스크, 전용 SELECT 계정이 필요하다.
  앱 보안 그룹 재사용만으로 공급자 통신이 차단되지는 않는다. 운영 전 egress, 실제 IAM, SNS 수신과 접속 부하를 검증한다.
- 전용 reader secret에 읽기 전용 DSN만 둔다. 작업 정의는 이미지 digest와 REPORT_TARGET을 고정한다.
  이 경로는 기존 report_job.execute에 신뢰 설정을 직접 넘긴다. 독립 CLI의 /etc 파일은 사용하지 않는다.
  입력 이벤트는 해시·버전 확인에만 쓴다. 임의 명령, 공급자 키, 운영 쓰기 역할을 넘기지 않는다.
- 데이터 버킷 아래 phase6/report/CC/inputs/{bundle SHA}/catalog.tar와 inputs/{policy manifest SHA}/ 아래
  policy-manifest.json, core-plan.json, validation.json을 사용한다. tar와 정책 매니페스트는 VersionId도 지정한다.
  선정 파일과 복구 CSV, 원문은 보고 버킷에 올리지 않는다. selection_sha256, result_catalog_sha256,
  정책 자체의 policy_sha256, selected는 격리 재적재와 대조한 값만 허용한다. 구형 PASS만으로 실행하지 않는다.
- generation은 입력·DB 대조 기준판·정책·이미지 중 하나가 변경될 때만 올린다. 새 기준판 결정을 자동화하기 전에는
  고정판 검증 전용이다. 완료 키가 있으면 워크플로에서 컨테이너를 생략한다. 경합하면 조건부 저장으로 한 작업만
  비교한다. 동시 기동 비용은 남는다. timeout 60~3600초, 잠금 만료는 추가 120초, 동일 판 시도는 최대 3회다.
  권한 오류·해시 오류·DB 단절·비정상 종료는 성공으로 처리하지 않는다. 실패 뒤 기존 마지막 성공을 보존한다.
  results/{run_id}에 보류·요약·매니페스트 순으로 최초 저장한다. control.json 조건부 갱신 후 완료 키를 쓴다.
  소비자는 파일 나열 대신 마지막 성공만 읽는다. 고립 파일과 만료된 잠금은 대조 후 회수한다.
- 생산 단계는 transition.collect에서 releases.run, catalog.version, build, pin, pack을 사용한다.
  별도 격리 볼륨과 생산자 콜백이 필요하다. 승인 전에는 수집·DB 교체·보강 경로를 예약에 연결하지 않는다.
  운영 전환 상태는 보고용 접두사 밖에서 관리한다. advance와 reconcile_pending은 승인 자료와 단계 영수증을
  검사하는 함수다. 운영 승인 발급, 실제 DB 교체와 S3 게시 어댑터, 공급자 전송은 배포하지 않았다.
  작업 중단 시 pending을 자동 삭제하지 않는다. 원격 결과를 확인하고 확정된 영수증만 별도 승인으로 복구한다.
- 분·일·월 제한은 기존 CallBudget, 유료 배치는 llm_budget의 공동 Valkey 장부와 국가별 apply 범위를 사용한다.
  응답 미확정 시 발송 상태와 예약을 유지한다. 일·월 경계에서 미정산을 먼저 확인한다.
  TourAPI 증액 만료와 초기화 시각 확인 전 기본 950건 정책을 유지한다. 장부 장애 시 발송하지 않는다.
  앱 즉시 승격·보강 큐와 Java BatchRunLock은 Python 국가 잠금과 별개다. 공통 영수증과 단일 소유권 확인 전
  유료 자동화 금지. 월간 FSQ는 비활성 유지. 재개 전 EXTRACT_COUNTRIES와 BATCH_WIKIDATA_COUNTRIES에서 JP 제외.
- Mac의 KR·JP·ops 30분 트리거와 원문 정리를 유지한다. 우선 report만 병행한다. 실제 전환 시 국가·원천·단계별로
  신규 쓰기 유입을 막고 기존 실행, 체크포인트, 미정산 건, 원문 정리 책임을 확인한 뒤 단일 소유권을 넘긴다.
  승인된 정상 주기와 복구 검증 후에만 해당 launchd를 별도 승인으로 종료한다. 실패 시 AWS 발송을 먼저 막는다.
- 운영 전 새 참조 집계와 ID 이관표를 고정하고 RDS 백업을 별도 복원해 검증한다. 이전 DB·S3 VersionId를 기록하고
  쓰기를 통제한 상태에서 DB와 불변 카탈로그를 함께 준비한다. current와 previous에 동일 세대의 DB 판과 SHA를 묶는다.
  앱은 현재 시작 시 고정 키를 읽으므로 버전 검증 및 소비 확인이 선행돼야 한다. 불일치 시 검색·승격을 차단하고
  이전 DB와 카탈로그를 함께 복구한다. 전환 중 새 사용자 기록은 별도 재대조한다. 검색·승격·일정 재조회 후 쓰기를 연다.
- 공급자 원문과 장기 보관 가능한 산출물을 분리한다. Hotpepper 원문은 24시간 내 제거한다. 버전 관리 버킷에서
  foursquare/의 180일 만료만으로 이전 버전이 없어지지 않는다. 약관에 따른 만료 기한과 비현행 버전 삭제,
  삭제 마커 검증을 기존 단일 lifecycle 구성에 통합하기 전에는 신규 원문을 저장하지 않는다.
- 마지막 성공 시각, 판, 대조 건수, 처리시간과 최대 RSS는 보고 결과와 제어 기록에서 읽는다. 국가별 평균과
  선정·보강·임베딩 수는 격리 증거에 기록한다. 운영 신선도·미정산·승격량·DB 부하·실제 소비 판은 추가 연동 대상이다.

## 검증 증거와 재현 범위

[격리 집계](isolated-evidence-20261203.json)에 국가별 SHA, 집계, 시간, CPU, 메모리, DB 크기와 시나리오를 남겼다.
원천 키 중복 7건이 있던 KR 초판 대신 kr-final과 phase6-verified/report-v3을 사용했다.
reconcile.py는 국가별 manifest.json과 selection.csv, 복구 파일, Parquet를 읽고 기존 시험 DB와 비교한다.
한국 최종판에는 inspect(Path(.../kr-final))을 사용한다. 사용자 참조 대조는 사본에 존재하는 세 테이블만 포함한다.
absent_searchable은 DB에서 빠지고 이름이 있는 보관 행 수다. 앱의 전체 검색 성공 건수로 해석하지 않는다.
실제 데이터 파일, 테스트 로그와 접속 정보는 PR에서 제외한다.

- isolated.py는 승인된 로컬 PostgreSQL 컨테이너에서 기존 sync._load_db의 COPY 3개를 동일한 읽기 전용
  스냅샷으로 실행한다. 한 연결에서 statement timeout 60초, 잠금 대기 2초를 적용한다. PostgreSQL 드라이버
  연결부는 로컬 psql로 대체한다. 별도 파일에서 확인한 최대 RSS는 macOS 바이트 단위다. CSV 크기는 임시 디스크
  일부만 나타낸다. DuckDB 전체 임시 디스크 최고점과 운영 RDS 부하, AWS 전송 시간은 아직 측정하지 않았다.
- contract_smoke.py에 생산 계약 폴더, 최종 대조 JSON, 기대 실행 결과 폴더, 격리 DB 이름을 넘긴다.
  입력은 로컬 파일, 게시 대상은 메모리다. 결과 3종을 생산 측과 바이트 단위로 대조하고 재전달 시 입력을 받지 않는다.
  일본은 기존 원천판을 두 번 대조했다. 전체판 정책 계약이 없어 budget_selection_missing인 후보 0은 확정값이 아니다.
- 별도 임시 프로젝트에 장소 담당의 소비 코드·V95 사본을 복사하고 일회용 pgvector와 Valkey로 검증했다.
  PlaceCatalogAliasTest, PlaceCatalogConfigTest, DraftPlaceResolverCatalogTest, PlaceCatalogPromoterIntegrationTest만 실행했다.
  해당 소스는 이 PR에 포함하지 않는다. 기존 한국·일본 시험 DB의 Flyway 이력 최댓값은 79와 91이다.
  운영 V94 이력은 기존 조회 기준이다. 사본의 물리 인덱스 차이로 운영 크기나 청구 절감률을 추정하지 않는다.

## 비용 가정과 검토 범위

서울 ARM 1 vCPU·4 GiB 시간당 0.05361달러에 로컬 대조 최대 시간과 기동 여유 30초를 적용했다.
월 30회 판 확인, 변경 1·4·30회, 카탈로그와 입력 묶음 두 판, 변경당 로그 1 MB와 14일 보관, 국가별 경보 하나다.
계산상 워크플로 전이당 0.000025달러와 예약당 0.000001달러를 가정했다. 동일 리전 전송 추가분을 0으로 뒀다.
원천 수집·재편성·재선별·유료 호출·백업·NAT 경유 및 리전 간 전송과 기존 RDS·Valkey 요금은 제외했다.
기존 장부의 월 보강 5달러와 임베딩 1달러는 국가 공통 내부 한도다. 사용액이나 전체 비용 보장이 아니다.
국가별 실제 수집량과 제공자 약관, 백업 용량과 복원 실측이 없으면 전 과정 비용을 확정할 수 없다.

## 승인 전 PR 분리

1. 장소 전용 기존 report 계약과 sync 변경, scripts/pilot/report_job.py, scripts/place_ops 및 관련 테스트를 선별한다.
   기존 cycle·보강 변경은 다른 작업과 중복 확인 뒤 별도 검토한다. 교통 파일은 제외한다.
2. report-runtime.tf.example, report-schedules.tf.example, report.tftest.hcl.example, 이 문서와 집계만 검토한다.
   Terraform 루트 반영은 별도 변경으로 분리한다. 워크플로와 기존 서비스의 실제 변경은 승인된 plan에서 확인한다.
3. 장소 담당의 V95와 승격 코드, 일본 전체판 계약, 쓰기 어댑터와 앱 버전 확인을 별도 검증한다.
   AWS 재실행, 운영 반영·배포, 유료 호출, Mac 종료는 묶어서 승인하지 않는다.
