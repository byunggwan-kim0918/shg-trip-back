# 장소 데이터 적재 + 벡터 임베딩 배치 파이프라인

> `SPRING_PROFILES_ACTIVE=batch`로 구동되는 별도 컨테이너(ECS Fargate Scheduled Task)에서 실행.
> 메인 API 서버와 같은 코드베이스를 공유하지만 **런타임은 완전히 분리**되어 있고, `@Scheduled`를
> 쓰지 않는 `CommandLineRunner` 기반 1회성 실행 → 완료 시 컨테이너 종료.

## 전체 흐름

```
Step Functions (월 1회)
  ExtractFSQ — fsq-extractor/extract.py (Python + DuckDB, 별도 이미지)
        FSQ OS Places Iceberg → 한국 12개 도시 + 해외 여행지 → S3 foursquare/dt={yyyy-MM-dd}/foursquare-places.csv
        · 도시 판정: locality가 도시명이면 그 도시, 비었거나 구·군이면 region, 둘 다 비면 좌표 범위.
          어느 경우든 그 도시 좌표 범위 안이어야 함. region 컬럼은 표준 영어 도시명(Seoul, Jeju…)으로 출력.
          (locality가 자유 텍스트라 표기가 제각각 — 영어 정확일치였던 예전엔 18만 건 중 1.5만, 제주 46건)
        · 사용자 신고(unresolved_flags: closed·doesnt_exist·duplicate…) 있는 행 제외
        · 갱신 기준: Landmarks and Outdoors 대분류 5년, 그 외 2년(박물관·사찰도 2년)
        · 프랜차이즈 제외(음식·음료만, 브랜드 목록은 매달 데이터에서 다시 뽑음):
          한글은 "… OO점" 지점명이 20개 이상인 브랜드, 영문은 같은 이름이 20번 이상 반복되는 상호
          (Starbucks·Paris Baguette 등 57개, 12개 도시 5,121행). 영문 업종 일반명(cafe·coffee·bakery…)은 제외.
          한글은 반복 횟수로 판정하지 않는다 — 고향집·서울식당 같은 흔한 상호가 걸린다. 판정 목록은 실행 로그에 남는다
        · Iceberg 스캔엔 단순 조건만 걸고 한국 행을 임시 테이블로 받은 뒤 규칙 적용
          (리스트 컬럼 조건이 파일 프루닝으로 밀리면 iceberg 확장이 내부 오류로 죽는다)
        · 해외(JP·CN·VN·TW): src/main/resources/destinations.json 여행지(국가별 중심·반경)로 배정. region = 여행지 표준 영어명
          - 국가별 여행지 범위 합집합을 단순 조건으로 한 번에 스캔 → 반경 안 + 반경 대비 가장 가까운 여행지
          - 갱신 기준: 식당 1년, 명소·야외 5년, 그 외 2년
          - 역할(명소·식음료·숙소·시장·교통 허브)만 남기고, 명소·교통의 승강장·개찰구·출구·탑승구·주차장 이름 제외
          - 체인: 글로벌 브랜드(다국어 별칭 목록) + 대상 여행지 전체에서 같은 상호 100곳 이상인 현지 대형 체인 제외.
            여행 코스형 브랜드(이치란·딘타이펑·하이디라오·콩카페 등)는 허용, 같은 브랜드는 여행지당 3곳(신호 순)
            상호(stem)는 앞머리 괄호(【公式】)·첫 괄호 이하·" - 지점명"·끝의 "…店"을 떼서 비교
          - signal 컬럼: 전화·웹사이트·SNS·오래 영업(등록 후 2·5년)·구체 업종 점수(0~6). 한국 행은 빈 값
          - 여행지 규모(선별 후 행 수)별 명소·식음료 상한(DESTINATION_CAPS, 6만+ 5000/7500 … 4천 미만 없음).
            순위는 signal → fsq_place_id 해시. 숙소·시장·교통 허브는 상한 없음
          - EXTRACT_COUNTRIES(쉼표 구분, all = 전체)로 국가를 고른다. 없으면 한국만(운영 월간 실행은 terraform이 JP,CN,VN,TW를 준다),
            목록에 없는 코드는 실패. 한국은 항상 포함
        · 규칙 테스트: fsq-extractor/test_extract.py (합성 테이블, CI extractor-test)
        · 이미지 빌드 컨텍스트는 shg-trip-back(-f fsq-extractor/Dockerfile) — destinations.json을 함께 넣는다
        · 필요 env: FSQ_ACCESS_TOKEN — Places Portal 개인 토큰, 유효기간 30일. 매달 갱신해 Secrets Manager에 넣어야 함
          선택 env: DUCKDB_MEMORY_LIMIT(기본 컨테이너 메모리의 75%, 알 수 없으면 3GB), DUCKDB_THREADS(기본 2)

  RunBatch — BatchJobRunner (CommandLineRunner, @Profile("batch"))
  [잠금] pg_try_advisory_lock으로 한 번에 한 배치만 돈다. 잠금을 못 얻으면 아무 단계도 돌지 않고 종료 코드 1.
         단계마다 batch_runs에 RUNNING을 먼저 쓰고 SUCCESS/FAILED로 바꾼다(run_id로 한 실행을 묶는다).
  [0] 일정 참조 장소 기록(PlaceReferenceGuard): 일정 스텝·대안·표지가 가리키는 장소의 이름 키·좌표·활성 여부
  [0] DestinationCatalogSync.run()  (batch.destinations.enabled, 기본 true, 외부 호출 없음)
        destinations.json·국내 12개 도시를 destinations에 ACTIVE로 맞추고, batch.destinations.candidates-file을 주면
        place-pipeline이 만든 GeoNames 후보를 없는 것만 CANDIDATE로 넣는다
        (python -m pipeline.cli destinations --geonames build/geonames/KR.txt build/geonames/JP.txt, 한·일 약 12.6만 곳)
        → 생성은 목록 밖 시·군·마을을 TownResolver로 잇는다: 사전 이름(영어·한국어·현지어 별칭) → 주소의 행정 이름(가평군·倉敷市)이
          든 장소가 모인 곳을 중심으로 삼고(사전 좌표와 30km 안, 없으면 주소만으로), 반경 안 장소의 지역 값(Gangwon·JP:adm1:31)을
          검색 지역에 더한다. 반경 안에 역할이 정해진 장소가 모자라면 준비 전 여행지로 알리고 requested_count를 올린다
        → 확인: --eval.mode=towns --eval.towns=scripts/eval/towns-kr.json(LLM 호출 없음)
  [0] PlaceInvalidationJob.adopt(): 보강·임베딩·장소 사실 입력 지문이 빈 행을 지금 값으로 채운다
  [1/4] FoursquareSeeder.seed()
        S3FoursquareCsvReader(prod) / 로컬 FoursquareCsvReader(local)
          → foursquare/dt={yyyy-MM-dd}/ 최신 파티션 CSV 읽기
        → 비여행 카테고리 제외(은행·병원·학교·버스정류장·도로·주차장·헬스장·놀이터 등 —
          BLOCKED_CATEGORY_KEYWORDS. 교회·공항·역·마트는 명소/동선 기점이라 남김)
        → 이름 255자·주소 500자로 자름(name+address 인덱스 행 크기 한도)
        → 1000행씩 chunk 분할 → processChunk(): 청크 한 트랜잭션 upsert, 실패하면 행마다 다시 넣어 문제 행만 실패로 셈
          (연결·시간 초과, 행 연속 10건 실패는 청크 실패. 청크 실패 또는 실패 행 1% 초과면 단계 실패)
        → CSV 내부 중복 제거(fsq_place_id) → upsertFoursquarePlace() native upsert
          (원문 필드만 쓴다. 이름·카테고리가 바뀐 행의 보강·임베딩·장소 사실은 아래 PlaceInvalidationJob이 비운다.
          카테고리가 바뀌면 역할은 여기서 비운다(보강 전 행도 역할 기록 배치가 카테고리로 다시 정한다).
          한글 이름이 한글 없는 이름으로만 바뀌면 이름을 두고, 이름이 바뀌면 name_ko를 비운다. 보강 실패 횟수는 이름·카테고리가
          바뀌면 0. deactivated_reason='stale' 행은 되살리고 누락 횟수를 지운다, 'policy'는 그대로)
        → 빠진 장소: 이번 CSV에 나온 (국가, 지역)마다 이번에 다시 나오지 않은 활성 Foursquare 행의 missing_runs를 올린다
          (CSV 내용 해시마다 한 번만 센다. 실패한 배치를 같은 추출로 다시 돌려도 횟수가 또 오르지 않는다).
          연속 min-missing-runs(기본 2)번 빠진 행만 deactivated_reason='stale'로 끈다(1000행씩). 공급처에서 한 번 빠진 것은
          폐업으로 보지 않는다. Wikidata·TourAPI와 연결된 행, 같은 곳으로 합쳐진 활성 행이 가리키는 대표 행은 끄지 않는다.
          실패 행이 난 지역은 건너뛰고, 지역 활성 행의 30%(max-ratio)를 넘으면 그 지역은 끄지 않고 경고만 남긴다.
          이번 실행 전체에서 끌 행이 활성 행의 5%(max-total-ratio)를 넘으면 아무것도 끄지 않고 실패한다.
          BATCH_FOURSQUARE_DEACTIVATE_STALE=false(기본, 운영은 true)면 누락 횟수만 올리고 끄지 않는다. 끈 행 수는 이력 deleted
        → PlaceSeedingHistory에 시작/완료/실패 이력 기록
  [1/4-보완] TourApiSeeder.seed()  (batch.tourapi.enabled=true일 때만)
        한국관광공사 TourAPI areaBasedList2 (12 관광지, 14 문화시설, 39 음식점, 32 숙박)
        → 대상: 광역시·제주는 areaCode, 도 안의 도시는 areaCode-sigunguCode (설정 토큰 형식).
          도 전체 토큰(7 울산·8 세종·31~38 도)은 도 이름 지역(Gyeonggi·Jeonnam…)으로 받고 도시 단위로 받는 시군구는 뺀다.
          법정동 코드는 세종 36110, 광주·전남 12(통합)라 전남은 12에서 광주 5개 구·여수를 뺀다. 같은 콘텐츠 id는 다시 넣지 않는다
        → 조회는 법정동 코드(lDongRegnCd·lDongSignguCd)로 변환해서 한다 — 지역코드 조회는
          areacode가 빈 신규 레코드를 놓친다(제주 관광지 162 vs 557건). 광주만 지역코드 유지
        → 쇼핑(38)은 신분류 SH01 백화점·SH02 몰·SH05 상가·SH06 시장만, 레포츠(28)는 골프 제외
          (수원 31-13, 강릉 32-1, 경주 35-2, 전주 37-12, 여수 38-13) — 기본값이 12개 도시 전부
        → 대상×타입당 최대 1000건, name+region 중복 스킵, source='tourapi', 대표이미지(firstimage) 저장
        → 필요 env: BATCH_TOURAPI_ENABLED=true, TOUR_API_SERVICE_KEY(data.go.kr, URL 인코딩된 키)
        → 호출은 모두 TourApiClient 한 곳: 기능별 하루 사용량을 api_call_usage(provider=tourapi:<기능>, day KST)에 남겨 실행이
          나뉘어도 같은 날 합계로 센다. 한도는 batch.tourapi.raised-until(2026-12-31)까지 raised-daily-limit(100,000), 뒤로는
          daily-limit(1,000)이고 reserve-ratio(5%)를 남긴다. 초당 max-calls-per-second(5)로 모든 스레드가 나눠 쓰고, 429·5xx는
          Retry-After·지수 대기로 4번까지 다시 부른다. api_call_usage에는 실제로 보낸 요청(calls, 재시도 포함)·성공(ok_calls)·
          실패(failed_calls)를 따로 남기고, 공급처의 한도 초과 응답(LIMITED_NUMBER_OF_SERVICE_REQUESTS_EXCEEDS_ERROR, 코드 22)은
          exhausted_at에 시각만 적는다. 그 기능만 그날 멈추고 다른 기능은 계속 부르며, 남은 일은 다음 실행이 잇는다.
          공급처의 기능별 실제 한도가 내부 한도(증량 10만)보다 작아도 요청 수가 부풀려지지 않는다
  [1/4-변경] TourApiSyncJob.run()  (batch.tourapi.sync.enabled)
        areaBasedSyncList2를 batch_cursors의 마지막 수정 시각부터 읽어 바뀐 콘텐츠의 tourapi_*_at을 비운다(같은 실행의 상세 조회가
        다시 채운다). 숨김(showflag=0)은 끄지 않고 listing_status 사실로만 남긴다
  [1/4-공식] TourApiDetailJob.run()  (batch.tourapi.detail.enabled)
        detailIntro2(영업시간·휴무·이용 요금·주차·예약·문의) → detailCommon2(전화·홈페이지·개요·대표 사진) → detailImage2(추가 사진)
        → 이름·좌표로 콘텐츠 id 연결(match-all이면 전 지역). 대상 순서는 일정 참조 → 최근 후보 → 인기도, 기능마다 남은 한도까지
        → 값은 place_fact_claims(source_kind TOURISM, source_ref tourapi:<id>, method dataset)에 두고 사진은 공공누리 1·3유형만 SERVE
        → 같은 정보를 웹 검색·LLM으로 다시 묻지 않는다(관광공사 홈페이지·전화가 있으면 수집기가 그 주소부터 본다)
  [1/4-행사] TourApiEventJob.run()  (batch.tourapi.events.enabled)
        searchFestival2 → place_events. 장소는 개최지(eventplace)가 DB 장소 이름과 맞을 때만 잇는다(주소의 짧은 지명으로 잇지 않는다)
  [1/4-관문] GatewaySeeder.seed()  (batch.gateways.enabled, 기본 true)
        destinations.json gateways(국제선 공항)를 그 여행지 장소로 넣는다(source='gateway', place_role TRANSIT)
        → 관문 공항은 대개 여행지 반경 밖(나리타 57km, 간사이 38km, 푸둥 33km)이라 FSQ 추출에 들어오지 않는다
        → 범위는 BATCH_GATEWAYS_COUNTRIES(기본 ALL). 같은 여행지·이름의 관문 행이 있으면 건너뛴다
        → 생성 경로가 요청 여행지의 관문을 후보 끝에 붙인다(관문 없는 근교 여행지는 관문이 있는 상위 여행지까지 올라간다)
        → 목록에서 뺀 관문(역·국내선 공항)의 DB 행은 남아 있어도 후보에 붙이지 않는다
  [1/4-명소] WikidataLandmarkSeeder.seed()  (batch.wikidata.landmarks.enabled=true일 때만)
        지역 대표 명소(사찰·궁·박물관·해변·산 등)를 Wikidata에서 받아 없는 것만 적재
        → 한국: 지역 bbox, 언어판 min-sitelinks(5, 지방 도시는 min-sitelinks-by-region) 이상
        → 해외(destinations.json): 여행지 반경 조회, 도시 5·경관 여행지 min-sitelinks-scenic(2) 이상.
          도시·행정구역 항목(인구가 있고 섬·관광지 분류가 아님)·국가(P17)가 다른 항목(샤먼 반경의 진먼 섬) 제외,
          중국은 홍콩·마카오 안 항목을 따로 물어 제외.
          반경이 겹치면 추출기와 같은 규칙(거리/반경 최소, 좌표가 여러 개면 그 값이 가장 작은 좌표)으로 한 여행지에만 넣는다.
          이미 있는지는 인기도 매칭과 같은 이름 조건으로 본다(활성 행의 QID, 명소 적재 행의 QID 포함)
          name = 현지 라벨(일본 ja, 중국 간체, 대만 번체, 베트남 vi), name_ko = 한국어 라벨.
          이미 있는 QID의 명소 행은 이름·여행지를 이 규칙에 맞추고 비어 있는 name_ko를 채운다
        → 분류: 사찰·궁·박물관·공원·해변·산 같은 시설에 더해 구역형 명소(쇼핑·보행자 거리, 상업지구, 번화가, 구시가,
          역사 지구, 하나마치, 차이나타운, 광장, 보행자 교차로, 보드워크, 호수, 야시장). 큰길·거리·동네 분류는
          국도·철도 노선·주택가가 섞여 받지 않는다. 분류가 큰길뿐이거나 없는 대표 명소(왕푸징·부이비엔·지우펀 옛거리·
          나카미세)는 EXTRA_LANDMARKS로 지정해 언어판 기준 없이 받는다
  [1/4-무효화] PlaceInvalidationJob.run()  (항상, 외부 호출 없음. 모든 적재 뒤, 역할 기록·보강·임베딩 전)
        지문별로 바뀐 입력에 걸린 것만 다시 만들 대상으로 돌린다(places.enrich_input_fp·embedding_text_fp, place_facts.input_fp)
        → 보강 입력(이름·카테고리·지역·국가)이 바뀐 보강 행: 보강 결과(태그·설명·역할·음식 종류·속성의 보강 키·추천 시간·
          입장료·알려진 정도)·임베딩·장소 사실을 비우고, 다른 곳이 됐을 수 있어 같은 장소 묶음(merged_into)을 푼다.
          TourAPI 공식 원문(attributes.official)은 남긴다(공식 입장료는 뒤의 [1/4-공식 요금] 단계가 원문에서 다시 채운다).
          옛 설명과 새 이름이 섞인 임베딩을 만들지 않는다
        → 임베딩 텍스트만 바뀐 행: 임베딩만 비운다 / 장소 사실 입력(이름·카테고리·좌표 소수 셋째 자리)이 바뀐 행: 사실을 지운다
        → 한 페이지(2,000행)의 비우기·묶음 풀기·사실 지우기는 한 트랜잭션이다
        → 지문이 빈 행은 지금 값으로 채운다. 보강 결과 쓰기(writeEnrichment)와 임베딩 저장은 그 입력의 지문을 같이 남긴다
        → 지운 장소 사실은 scripts/eval/place-facts.py를 로컬 복사본에서 다시 돌려 운영에 복사할 때까지 비어 있다
          (그동안 그 장소는 휴무 요일·방문 가치 판정 없이 생성된다. 지문은 다음 배치가 채운다)
  [1/4-공식 요금] TourApiDetailJob.reparseStoredFees()  (항상, 무효화 뒤, 외부 호출 없음. "이 단계만" 실행에서도 돈다)
        저장된 관광공사 요금 원문(attributes.official의 usefee·usefeeleports)을 지금 판독 규칙(OfficialHoursParser.admissionFee)으로
        다시 읽어 금액이 다르면 admission_fee를 바꾼다. 공식 입장료를 쓰는 곳은 상세 조회와 이 단계뿐이고, 무효화가 비운 입장료도
        여기서 다시 채운다. 판독되지 않는 원문은 기존 값을 둔다. 상세를 조회한 장소는 다시 조회하지
        않아, 판독 규칙이 바뀌어도 이 단계 없이는 모델 추정 입장료가 남는다(운영 월간 실행은 상세 조회를 켜지 않는다)
        · 판독: 성인 요금 표기 성인·어른·대인·일반·개인 + 나이 괄호, 금액 앞 이름에 주차·대여·체험·프로그램·회비·강좌 등이 있으면 비움
  [2/4] WikidataSitelinksJob.run()  (batch.wikidata.enabled=true일 때만 — 운영 ecs.tf에서 켬)
        지역 bbox(장소 좌표 2~98 백분위 + 여유 0.05도)당 SPARQL 1회(언어판 1개 이상 항목만)
        + 항목 300개씩 한국어 별칭·분류(P31) 조회 + 실행당 식음료 분류 목록 1회. 일시 오류는 3회 재시도.
        → 항목이 장소를 고른다(유명한 항목부터, 반경 2km):
          · 장소 이름(괄호·도시명 제거, 띄어쓰기 무시) = 항목 라벨의 앞부분 단어 묶음(한글) 또는 라벨·별칭 전체.
            장소 이름에 항목에 없는 단어가 있으면 안 붙는다 — "창덕궁 후원"·"연세대학교 정문"이 본체를 못 가져간다
          · "A과 B" 꼴 장소(TourAPI "창덕궁과 후원")는 A로도 맞춘다
          · 식음료 분류 항목은 식당 행에만, 나머지는 식당이 아닌 행에만(한식당 "창덕궁"이 궁궐 점수를 못 가져간다)
          · 행정구역 행(States and Municipalities, 동·구·시 등으로 끝나는 Foursquare 행)·버스 정류장은 받지 않는다
          · 같은 이름의 소스별 중복 행에는 카테고리 등급(명소 > 숙소·상점·교통)이 가장 좋은 행 전부에 붙인다
        → 해외 지역(destinations.json)은 규칙이 다르다:
          · 범위는 여행지 반경(0.25도 격자로 나눠 조회), 장소 수 하한 없음
          · 항목의 ko·ja·zh(간체·번체)·en·vi 라벨·별칭 전체와 장소 이름 전체가 같아야 붙는다(앞부분 묶음 없음).
            장소 이름의 괄호 속 병기는 뗀다
          · 문자 종류가 바뀌는 이름("外滩 The Bund")은 뒤 묶음이 같은 항목 이름 그대로이거나 이름 + 분류어(temple·shrine·
            market·park 등)일 때만 첫 묶음으로 붙는다("龍安寺 Ryoan-ji Temple"은 붙고 "東大寺 Todaiji Nandaimon"은 안 붙음)
          · 끝 지점명 단어(…店·…門市)를 뗀 이름은 식음료 항목(체인)에만 붙는다("一蘭 天神西通り店" → 一蘭, "黒門市場 鮮魚店"은 안 붙음)
          · 도시·행정구역 항목(인구가 있고 섬·관광지 분류가 아님)은 붙이지 않는다. 에노시마(섬)·시탕(AAAAA 관광지 고진)은 붙는다
          · 이름 전체가 같은 항목만 한국어 라벨로 비어 있는 name_ko를 채운다(채운 이름은 매칭이 바뀌어도 남는다)
        지역 전체를 0으로 덮고 매칭분만 쓰는 걸 한 트랜잭션으로 매번 전량 재계산. 조회가 하나라도 실패하면 그 지역은 지난 값 유지.
        BATCH_WIKIDATA_REGIONS·BATCH_WIKIDATA_COUNTRIES로 범위를 좁힌다(명소 적재도 같은 설정).
        국가 기본값은 KR — 나라를 적재할 때마다 늘린다(EXTRACT_COUNTRIES와 같이). 대소문자 무관, ALL은 전 국가,
        빈 값·모르는 코드는 단계 실패. 일본을 넣으면 기존 일본 명소 행 이름이 현지어로 바뀌므로 name_ko를 화면·프롬프트에
        쓰는 배포 뒤에 넣는다. WDQS 429는 Retry-After만큼 기다려 재시도.
        ※ 보강보다 먼저 돈다 — 보강이 인기도 순으로 처리하려면 필요
  [2/4-사진] CommonsImageJob.run()  (batch.commons-images.enabled, 기본 true)
        먼저 사진을 고른 항목(image_wikidata_id)과 지금 항목(wikidata_id)이 다른 행의 공용 사진을 지운다
        (Wikidata 매칭이 바뀌거나 빠진 행). 이 중 지금 항목이 있는 활성 방문지는 같은 실행에서 새 항목 기준으로 다시 고른다.
        지울 행이 공용 사진 행의 20%를 넘으면 매칭 단계 회귀로 보고 지우지 않은 채 단계 실패.
        사진이 없고(image_url IS NULL) Wikidata 항목이 있는 활성 방문지(NOT_VISITABLE 제외), 유명한 곳부터
        → 항목 200개씩 SPARQL로 대표 사진(P18, 여럿이면 이름순 첫 파일)
        → 파일 50개씩 위키미디어 공용 imageinfo(960px 썸네일·Artist·LicenseShortName)
        → image_url(썸네일 주소, 축소본은 thumb.wikimedia.org·원본 크기는 upload.wikimedia.org, utm 쿼리 제거)
          ·image_credit(태그 뗀 작성자)·image_license·image_source_url(파일 페이지)·image_wikidata_id(고른 항목).
        파일은 받지 않고 주소만 둔다(TourAPI 사진과 같은 방식). 라이선스나 썸네일이 없는 파일, 파일 서버가 아닌 주소(파일 형식
        아이콘)는 쓰지 않고, 그사이 사진이 채워진 행은 덮지 않는다. 실패 요청이나 파일 서버가 아닌 썸네일이 20%를 넘으면
        단계 실패. 역할 기록 뒤라 비방문 장소에는 붙지 않는다.
        일정 표지는 사진 있는 스텝이 없으면 일정 지역에서 사진이 있는 가장 유명한 관광지를 쓴다(ItinerarySaveHelper).
  [2/4-웹 사실] PlaceWebFactJob.run()  (batch.web-facts.enabled, 기본 true, 외부 호출 없음)
        출처별 사실(place_fact_claims) → opening_hours(+출처 site·tourism·listing)·입장료(+admission_fee_source)·website_url·phone,
        사진 없는 장소에 SERVE 사진 후보. 관광공사 원문 영업시간은 장소 공식 사이트만 덮고, 출처 사실이 거둬지면 웹에서 쓴 값을 지운다
  [3/4] BatchEnrichScheduler.enrich()  (batch.enrich.enabled=true일 때만)
        ※ 환경 규약: 운영(AWS)은 상시 ON(terraform/ecs.tf batch task에
          BATCH_ENRICH_ENABLED=true 고정) → 임베딩 전 항상 보강. 로컬은 기본값 false →
          enrich 없이 적재(비용·시간 절약). enriched_at IS NULL 게이트라 신규 유입분만 증분 보강.
        enriched_at IS NULL AND active=true 인 장소를 1000건씩 조회 — 인기도 → 비식당 → 이름 → id 순(이름 순은 체인 지점을 한 페이지에 모은다),
        Wikidata 매칭을 아직 거치지 않은 행(wikidata_matched_at IS NULL)은 다음 실행으로 미룸
        (인기도 없이 보강하면 유명 식당이 설명 없이 완료된다. 매칭 실패 지역·국가 범위 밖 신규 행이 여기 걸린다.
        미룬 건수는 "Wikidata 매칭 전이라 보강을 미룬 장소 N건" 로그),
        응답이 3번 실패한 행(enrich_attempts ≥ 3)도 제외("보강 응답이 3번 실패해 제외된 장소 N건" 로그). 장소 탓인
        실패만 센다: 응답이 JSON이 아닌 경우와 성공이 있는 묶음의 요청 오류(invalid_request_error). 만료·취소,
        일시 오류(overloaded·api_error), 성공 0건 묶음의 오류(모델명 등 묶음 전체 장애), 결과 누락, 저장·코드 오류는
        세지 않는다. 원문 이름·카테고리가 바뀌면 0으로 돌아간다.
        이번 실행에서 실패한 id는 쿼리에서 제외. 연속 3개 청크가 전부 실패하면 중단(API 키 오류 등).
        결과 대기 시간 초과(batch.enrich.max-poll-duration, 기본 24h)·전부 만료된 묶음은 중단 횟수에 세지 않는다.
        결과 다운로드 실패는 센다(batchId를 로그에 남겨 resume으로 다시 반영). 이번 실행 실패가 2만 건을 넘으면 멈춘다.
        상태 조회가 429 아닌 4xx(없는 batchId·키 오류)면 바로 실패. 제출·상태 조회의 429는 Retry-After만큼 기다려 재시도.
        batch.enrich.max-duration(기본 10h)이 보강 단계 전체(결과 대기 포함) 상한이다. 지나면 새 묶음을 내지 않고
        기다리던 묶음도 끊는다(Step Functions 36h 안에 임베딩 단계까지 돌게). 나라 적재 단독 실행은 늘린다.
        (BATCH_ENRICH_REGIONS="Jeju,..."로 지역 스코프 가능 — 비우면 전체. 운영은 비워서 전 지역)
        (BATCH_ENRICH_CATEGORY_PREFIX="Dining and Drinking"으로 카테고리 스코프 가능 — 대상 순서가 명소 먼저라 식당 견본을
         따로 뽑을 때 쓴다. BATCH_ENRICH_MAX_PER_REGION은 지역 목록과 함께 써야 지역별로 센다)
        (BATCH_ENRICH_COUNTRIES="JP,TW"로 국가 스코프 — 그 나라 활성 장소가 있는 지역 목록으로 바꿔 BATCH_ENRICH_REGIONS와
         겹친다. 겹치는 지역이 없으면(국가 코드 오타 등) 단계 실패. 지역 목록이 되므로 MAX_PER_REGION도 지역별로 세고,
         지역이 필요한 v2·ingredients 모드도 국가만 주면 그 나라 전체를 돈다)
        → 실행 전 견적: 대상 수(국가·식당 여부별)와 예상 토큰·비용을 "v1 보강 견적" 로그로 남긴다(요청 묶기 몫은 빼지 않은 상한).
          BATCH_ENRICH_DRY_RUN=true면 견적·대상 수만 남기고 요청은 보내지 않는다(v1 뒤 소개 다시 쓰기 후보 수도 남긴다).
          재반영(RESUME_BATCH_ID)도 하지 않는다. 견적 조회가 실패하면 경고만 남기고 보강은 돈다
        → 요청 상한 BATCH_ENRICH_MAX_REQUESTS(기본 200,000, 0=무제한). 새로 들어온 장소는 모두 보강하도록, 나라 하나를 통째로
          적재한 달(일본 약 19만)도 넘지 않게 잡았다. 보강된 장소가 버그로 한꺼번에 다시 대상이 될 때만 걸린다. 그보다 큰 나라를
          적재하는 실행이나 견본 실행은 값을 따로 준다. 패스(v1, 이어지는 소개 다시 쓰기)마다 센다. 닿으면 새 묶음을 내지 않고, 대상이
          남았으면 남은 대상 견적을 경고로 남긴 뒤 보강 단계를 실패로 끝낸다(종료 코드 1, batch_runs FAILED. 뒤 단계는 돈다).
          비용은 실행 전 견적 로그와 dry-run으로 먼저 본다
        → 요청 본문이 글자까지 같은 장소(주소를 묻지 않는 국내 체인 지점 등)는 묶음 안에서 요청 하나로 묻고 결과를 장소마다 쓴다.
          묶음 크기(chunk-size)는 요청 수로 센다. 로그 "요청 본문이 같은 장소 N건을 요청 M건으로 묶음"
          (국내 대상 모의 계산: 페이지 안 묶기로 요청 13.8% 감소. 국내 식당 프롬프트에는 지역이 없어 도시가 달라도 같은 요청이다)
        → 보강 배치 경로(llm.routing.tasks.place-enrich-batch, 기본 OpenAI Batch API·gpt-6-luna·추론 끔, 50% 할인) 제출 → 폴링 → 결과 JSON 파싱
          규칙(응답 형식·가이드)은 장소와 무관해 첫 developer 메시지(Anthropic은 system)에 두고 캐시한다. 장소 정보만 user로 간다.
          같은 갈래(국내·해외, 업종, 물을 항목)끼리 system이 글자까지 같아야 캐시가 맞으므로 규칙에 장소 값을 넣지 않는다
        → tags/description/recommended_time_slots 갱신
        → 식당·카페·술집(카테고리 "Dining and Drinking …")은 DiningEnrichment 규칙:
          업종(식당/카페/베이커리/디저트/술집/간식)을 카테고리로 정해 태그 첫 자리에 넣고, 업종과 어긋나는
          태그(식당의 카페·커피·빵, 카페의 한식·식당)·홍보어·지역명은 코드로 지운다 — 동선 층의
          isMealPlace/isCafeLike가 같은 키워드 목록(isNonMealTag/isRestaurantTag)으로 판정한다.
          총칭("Dining and Drinking > Restaurant")일 때만 모델이 이름을 보고 업종을 고른다.
          설명은 Wikidata에 잡힌 곳(sitelinks > 0)만 받는다(모델이 동네 식당을 모른다). 체류시간은 업종 기본값,
          입장료는 넣지 않는다. 출력은 평균 40토큰대로 관광지 프롬프트(240토큰)의 1/5 수준(입력은 규칙이 길어 더 많다)
        → 해외 장소(country JP·CN·TW·VN, OverseasEnrichment)는 같은 항목에 더해:
          · 프롬프트에 국가·여행지(한국어 이름)·주소
          · name_ko가 비어 있으면 한국어 표시 이름을 묻는다(한국 통용명 우선, 없으면 외래어 표기법 발음 + 일반 명사는
            한국어, 지명은 뜻으로 옮기지 않음, 지점명은 "○○점"). 이미 있는 name_ko(Wikidata·보정표)는 덮지 않는다.
            저장한 이름은 다시 묻지 않아 검증한다: 괄호 병기는 떼고, 한자·가나가 남거나 "없음"·자리표시자면 버린다
          · 관광지 입장료는 현지 통화 금액(admission_fee_local) + 통화(admission_currency), admission_fee(원)는 비움.
            통화별로 있을 수 없는 금액(천 단위로 줄인 동, 원화로 적은 엔)은 버린다
          · 식당 태그는 한국에서 부르는 요리 이름(라멘·훠궈·쌀국수…), 음식 종류는 요리 이름 → MEAT·SEAFOOD·NOODLE·SOUP
          · 그 장소의 나라·여행지 이름도 지역명 태그로 지운다(다른 나라 이름은 음식 태그라 남긴다)
          · 식당은 traveler_fame이 1 이상일 때만 설명을 받는다
          · 야시장(FSQ "Dining and Drinking > Night Market")은 관광지 프롬프트로 보강해 MARKET 역할을 받는다.
            인기도 매칭도 비식음료 항목과 맞춘다
        → traveler_fame(0 그 밖 / 1 현지에서 이름난 곳 / 2 가이드북·미쉐린급, 확신 없으면 0)은 국내·해외 관광지·식당 모두 묻는다.
          Wikidata 언어판이 없는 곳(국내 숲길·노포, 해외 식당·야시장)의 유명도 대용이고, PlaceProminence가 언어판 수로 바꿔
          유명도 점수에 쓴다(일정의 유명·한적 성향 FameMix가 그 점수로 채우는 순서를 정한다). 국내 식당 설명은 지금처럼
          Wikidata에 잡힌 곳만 받는다
        → 결과는 보강 컬럼만 쓴다(writeEnrichment). 웹에서 확인한 입장료(admission_fee_source가 있는 행)는 모델 추정으로 덮지 않는다. 엔티티째 저장하면 제출~결과 사이(최대 하루)에 바뀐 컬럼을
          그때 읽은 값으로 되돌린다. 이미 보강된 행과 요청 뒤 이름·카테고리·지역·국가가 바뀐 행에는 쓰지 않는다(쓰기 0건은
          실패가 아니라 건너뜀). custom_id는 place_{id}_{보강 입력 지문}이라 재반영도 입력이 바뀐 장소에는 쓰지 않는다
        → 관광지 응답은 허용 시간대만 받고, 태그는 "#"·빈 값·중복을 떼고 10개(20자)까지 받는다. 태그·설명·역할이 모두 비면
          보강 완료로 찍지 않고 실패(enrich_attempts)로 센다
        → 성공분은 바로 재임베딩, 실패분만 embedding=NULL → 다음 단계에서 재임베딩
          (임베딩 텍스트가 tags/description을 포함하므로 재임베딩 없이는 검색에 미반영)
        → 결과 반영만 다시 할 때: BATCH_ENRICH_RESUME_BATCH_ID="batch_a,batch_b" — 결과의 custom_id로 장소를
          읽어 반영하고 새 보강은 하지 않는다(재제출·재과금 없음, OpenAI 결과 파일 기본 30일 보관. 배치 id 접두어로 만든 공급자를 찾고, 꺼진 공급자의 배치는 받지 않는다). 같은 요청으로 묶여 결과 행이 없는
          장소(결과 파일에는 질문을 보낸 대표만 있다)는 반영되지 않고 다음 실행에서 다시 묻는다. 그 사이 보강된 행은
          덮지 않고(v2는 속성 버전, ingredients는 주재료 키 기준) 실패 횟수도 올리지 않는다. ingredients 결과는
          custom_id(place_{id}_{입력 지문})로 요청 입력을 확인해 그사이 이름·업종·태그·메뉴가 바뀐 장소에는 쓰지 않는다.
          결과 파일의 모드(도구 이름)가 BATCH_ENRICH_MODE와 다르면 반영하지 않고 실패로 끝낸다
        → 모드(BATCH_ENRICH_MODE, 기본 v1): v2는 후보 등장·인기 장소의 속성(업종·세부 유형·등산 난이도 등)만,
          ingredients는 끼니·술집 역할 식당의 주재료(attributes.ingredients: PORK·BEEF·CHICKEN·DUCK·LAMB·OTHER_MEAT·
          SEAFOOD)만 분류한다. 둘 다 BATCH_ENRICH_REGIONS가 필요하고 해당 JSONB 키만 바꿔 태그·설명·임베딩은 그대로다.
          주재료는 못 먹는 음식 조건(PlaceRestrictions)이 읽는다. 태그는 주재료와 요리 형태(탕·국밥·면요리)를 한 갈래로만
          적어 설렁탕·돈카츠의 고기 종류가 남지 않는다. 빈 목록은 "물었고 고를 것 없음"이라 다시 묻지 않는다.
          월간 파이프라인은 v1만 돌아 새로 들어온 식당의 주재료는 ingredients를 따로 돌려야 채워진다.
          대상은 끼니·술집 역할과 쉬어 가는 자리로 쓰는 간식·노점(snack place·food truck·food stand, 보강 업종 SNACK)이다.
          v1 보강(태그·설명)을 마친 행만 묻고, v1이 태그·설명을 다시 쓰면 주재료를 지운다.
          역할이 아직 없는 행은 보강 업종(MEAL·BAR·SNACK)으로, 업종도 없으면 식음료 카테고리 전체로 고른다.
          모드 값을 알 수 없으면(오타 등) v1로 돌지 않고 보강 단계가 실패한다
        → ingredients 실행 절차
          · 속성 보강(v2) 결과도 요청 입력 지문을 custom_id에 붙이고, 이미 이 버전으로 분류된 행에는 쓰지 않는다
          · 이 단계만: BATCH_ENRICH_ENABLED=true BATCH_ENRICH_MODE=ingredients BATCH_ENRICH_REGIONS=<지역들>
            BATCH_FOURSQUARE_ENABLED=false BATCH_GATEWAYS_ENABLED=false BATCH_ROLE_BACKFILL_ENABLED=false
            BATCH_COMMONS_IMAGES_ENABLED=false BATCH_NAME_KO_OVERRIDES_ENABLED=false
            BATCH_TOURAPI_ENABLED=false BATCH_TOURAPI_IMAGE_BACKFILL=false BATCH_WIKIDATA_ENABLED=false
            BATCH_WIKIDATA_LANDMARKS_ENABLED=false (운영 태스크 정의가 이 넷을 켜 둔다. 임베딩 단계는 늘 돌지만 바뀐 행이 없다)
          · 실행 전 확인: v1 보강을 못 받는 식당(실패 3회·Wikidata 매칭 대기)은 주재료도 묻지 않는다. 건수가 크면
            대상 조건을 넓힐지 정한다(v1이 나중에 태그를 쓰면 주재료를 지워 넓혀도 틀린 답이 남지 않는다)
            SELECT count(*) FILTER (WHERE enrich_attempts >= 3),
                   count(*) FILTER (WHERE enrich_attempts < 3 AND wikidata_matched_at IS NULL)
            FROM places WHERE active AND enriched_at IS NULL AND category LIKE 'Dining and Drinking%'
              AND (place_role IS NULL OR place_role <> 'NOT_VISITABLE')
          · 첫 실행은 BATCH_ENRICH_MAX_PER_REGION으로 견본만 돌리고 로그의 "주재료 보강 대상 N건"과 "주재료 분포"를 본다.
            요청당 입력 약 300토큰 + 시스템 프롬프트 캐시 읽기 약 1,300토큰, 출력 약 40토큰
          · TourAPI 상세(BATCH_TOURAPI_DETAIL_ENABLED)를 먼저 돌린다(같은 실행에서 켜도 보강보다 먼저 돈다). 상세 원문의
            대표 메뉴(firstmenu·treatmenu)가 바뀌면 그 메뉴를 보고 다시 묻도록 주재료를 지운다. 업종 카테고리를 고친 행
            (refineGenericTourApiDiningCategory)과 Foursquare 재적재에서 업종·원문 이름이 바뀐 행도 지운다
          · 반영 뒤 확인: 고깃집 중 돼지·소 한쪽만 받은 곳을 훑어본다(돼지갈비·한우 전문점은 정상이라 건수보다 목록)
            SELECT name, attributes -> 'ingredients' FROM places
            WHERE (category ILIKE '%bbq%' OR name ~ '갈비|막창|곱창|焼肉') AND name !~ '갈비탕'
              AND attributes -> 'ingredients' ?| array['PORK','BEEF'] AND NOT attributes -> 'ingredients' ?& array['PORK','BEEF']
            ORDER BY last_candidate_at DESC NULLS LAST LIMIT 100
          · 프롬프트를 고쳐 다시 물을 때: UPDATE places SET attributes = attributes - 'ingredients'
            WHERE region IN (...) AND attributes ? 'ingredients'
        → descriptions 모드: 장소 소개에 평판·권유 문구(인기·유명·맛집·추천·대표적인·명소로·현지인이 즐겨 찾는 등,
          DescriptionRewrite.REPUTATION_REGEX)가 있거나 해외가 아닌 장소 소개의 한글에 한자·가나가 붙은 행("适합니다")만
          rewrite_description 도구로 고쳐 쓴다. 보강을 마친 방문 장소(NOT_VISITABLE 제외)만 고른다. 기존 소개에 있는 정보
          (어떤 곳인지, 보고 먹고 할 수 있는 것, 풍경·위치 특징)만 남기고 새 내용은 지어내지 않는다. 장소 이름에 든 낱말
          ("소문난 국밥", "명성교회")과 이름을 따라 쓴 한자("石佛寺는")는 SQL 후보에 걸려도 요청하지 않는다.
          보낼 때의 소개가 그대로인 행만 바꾸고 바뀐 행은 바로 다시 임베딩한다. 그사이 소개가 바뀐 행은 실패로 세지 않는다.
          고친 소개에도 평판 문구·섞인 글자가 남거나 기존 소개보다 눈에 띄게 길면 반영하지 않고 다음 실행에서 다시 묻는다.
          이렇게 3번 실패한 행은 description_rewrite_attempts로 빠진다("소개 고쳐 쓰기에 3번 실패해 제외된 장소 N건" 로그).
          v1 보강이 소개를 새로 쓰면 횟수는 0으로 돌아간다
          · 월간 실행: v1 보강이 끝나면 같은 단계에서 이 모드를 이어서 돈다(batch.enrich.rewrite-descriptions, 기본 true,
            BATCH_ENRICH_REWRITE_DESCRIPTIONS=false로 끔, BATCH_ENRICH_CATEGORY_PREFIX 견본 실행에서는 건너뜀). v1 프롬프트의 설명 가이드(DescriptionRewrite.ENRICH_RULE)를 어기고
            남은 평판 문구를 여기서 고친다. v1 결과에서 문장을 빼지 않는다(사실과 평판이 한 문장에 붙는 일이 많다)
          · 이 단계만: BATCH_ENRICH_ENABLED=true BATCH_ENRICH_MODE=descriptions + ingredients 절차의 다른 단계 끄기 설정.
            지역 목록 없이 전체를 돌 수 있다(BATCH_ENRICH_REGIONS로 좁힐 수 있다). 결과 재반영(BATCH_ENRICH_RESUME_BATCH_ID)은
            월간 실행이 낸 묶음도 BATCH_ENRICH_MODE=descriptions로 한다
          · 첫 실행은 BATCH_ENRICH_MAX_PER_REGION(지역 목록 없으면 전체 합계 상한)으로 견본을 돌리고 바뀐 소개를 훑어본다
          · 남은 후보 확인(로그 "소개 다시 쓰기 후보 N건"과 같은 조건이라 이름 속 낱말·한자만 걸린 행도 센다.
            :reputation은 DescriptionRewrite.REPUTATION_REGEX, :overseas는 OverseasEnrichment.COUNTRIES):
            SELECT count(*) FROM places WHERE active AND enriched_at IS NOT NULL AND btrim(COALESCE(description, '')) <> ''
              AND description_rewrite_attempts < 3 AND (place_role IS NULL OR place_role <> 'NOT_VISITABLE')
              AND (description ~ :reputation OR ((country IS NULL OR country NOT IN (:overseas))
                   AND description ~ '[\uAC00-\uD7A3][\u3005-\u3007\u3021-\u3029\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF\U00020000-\U0003134F\u3040-\u30FF]|[\u3005-\u3007\u3021-\u3029\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF\U00020000-\U0003134F\u3040-\u30FF][\uAC00-\uD7A3]'))
        ※ recommended_time_slots는 DayTiming.timePreference()가 소비 —
          야간 골프장 같은 시간대 부적합 배치 방지
  [3/4-이름] NameKoOverrideJob.run()  (batch.name-ko-overrides.enabled, 기본 true)
        name-ko-overrides.tsv(키: Wikidata QID 또는 "국가코드:원문 이름")의 한국어 이름으로 name_ko를 덮는다.
        QID 키는 식음료 행에 적용하지 않는다(체인 항목이 여러 지점에 붙어 있다). 체인은 "국가코드:원문 이름"으로 적는다.
        Wikidata 한국어 라벨이 정식명이라 한국 여행자가 쓰는 이름과 다른 곳(로쿠온지 → 금각사)을 적는다.
        표만 고치면 재보강 없이 다음 배치에 반영. 바뀐 행은 embedding=NULL
  [4/4] EmbeddingBatchJob.execute()
        embedding IS NULL AND active=true 인 장소를 100건씩 페이징 조회
        → EmbeddingTextBuilder.buildText(): 한국어 문장 "{한국어 이름}({원문 이름})은 {카테고리 마지막 단계}입니다. {태그, …}와 관련된
          곳입니다. {설명}". 지역(검색 SQL이 먼저 거른다)과 카테고리 대분류(많은 장소가 같다)는 넣지 않는다.
          태그 중 그 장소의 지역·나라 이름과 같은 것(서울, 제주도, 도쿄, 일본)도 임베딩 글에서만 뺀다(DB 태그는 그대로).
          형식을 바꾸면 텍스트 지문이 모두 바뀌어 다음 배치의 무효화 단계가 전 장소 임베딩을 다시 만든다(20만 건 이상이면
          근사 검색 인덱스를 내렸다가 다시 만든다). 카탈로그(Parquet)의 임베딩도 같은 형식으로 다시 만들어야 한다
        → EmbeddingService.embedBatch() (OpenAI text-embedding-3-small, dimensions=768)
        → PgVectorPlaceSearchService.storeBatch() (JDBC batchUpdate, ::halfvec 캐스팅) + embedding_text_fp(텍스트 지문)
        ※ 순서 주의: enrich가 임베딩보다 먼저다 — 같은 실행 안에서 보강 내용이 임베딩에 반영되도록.
        ※ 미임베딩이 batch.embedding.ann-rebuild-min-pending(기본 20만) 이상이면 HNSW 인덱스를 내렸다가 끝나고
          다시 만든다(maintenance_work_mem = VECTOR_ANN_BUILD_MEMORY, 기본 1GB — DB 메모리의 1/4 이하로. RDS를
          줄이면 이 값도 줄인다).
          나라 하나 적재는 인덱스를 둔 채 넣어 운영 검색이 느려지지 않는다.
        ※ name_ko가 원문 이름과 같으면 임베딩 텍스트에 넣지 않는다. Wikidata가 name_ko를 채우면 보강이 끝난 행만
          임베딩을 다시 만든다(보강 전인 행은 보강 결과 반영 때 다시 만들어진다)
          OpenAI 429는 retry-after(-ms)만큼 기다려 재시도
  [5] 일정 참조 장소 확인(PlaceReferenceGuard): [0]의 기록과 비교해 사라진 참조가 있으면 단계 실패. 이름이 바뀌거나
        1km 넘게 옮겨지거나 꺼진 참조는 개수와 예를 로그에 남긴다(일정은 장소 행을 그대로 참조해 화면이 같이 바뀐다)
  [4/4-같은 장소] PlaceLinkJob.run()  (batch.place-links.enabled, 기본 false, 임베딩 뒤)
        가까운 장소 행 쌍을 같은 곳(SAME)·한쪽이 다른 쪽에 딸린 일부·다른 곳으로 판정해 place_pair_verdicts에 남기고,
        행마다 합쳐지는 대표 행을 places.merged_into_id(merge_relation SAME·PART)에 기록한다.
        출처마다 같은 곳이 다른 언어·옛 이름(부산타워·부산다이아몬드타워)으로 따로 있어 이름 규칙으로는 못 잡는다.
        읽는 쪽 계약: merged_into_id가 있는 행은 후보에서 뺀다(관계와 무관). 가리키는 행은 합쳐지지 않았고 검색에 나오며
        구역 이름·음식 거리가 아닌 행이다(대표가 그런 행이 못 되는 묶음은 합치지 않는다)
        사용자가 고른 행은 합쳐졌어도 그대로 쓰고, 가리키는 행을 모든 후보 추가 경로에서 뺀다(딸린 일부를 고르면 큰 장소도
        빠진다). 같은 곳의 여러 행을 함께 고르면 대표 행(없으면 먼저 고른 행) 하나만 남긴다
        대표 행이 적재에서 비활성이 되면 다음 실행까지 합쳐진 행도 숨어 그곳이 검색에서 빠진다. 운영에서 켜려면 월간 실행에
        이 단계를 함께 붙인다
        → 대상(같은 지역·같은 종류, PlaceLinkRepository.findNearPairs)
          · 관광(SIGHT·ACTIVITY·MARKET·SHOPPING): 150m 안, 후보로 나왔거나 언어판·관광공사 행이 낀 쌍.
            이름 근거(같은 Wikidata 항목·괄호 설명/영문 꼬리를 뗀 같은 이름·한쪽 이름이 다른 쪽으로 시작)가 없으면 40m 안만
          · 숙소: 150m 안, 후보로 나왔거나 한쪽 이름이 다른 쪽으로 시작하는 쌍 / 식당: 60m 안, 이름 앞부분이 겹치는 쌍
          · 역할(place_role)이 없는 미보강 행은 대상이 아니다. 보강으로 역할이 생기면 다음 실행에서 잡힌다
        → 대소문자·띄어쓰기·문장부호만 다른 이름은 묻지 않고 같은 곳으로 남긴다. 나머지는 같은 장소 판정 배치 경로(place-link-batch) 도구 강제 호출
          (PlacePairJudge, 보강 설명은 넣지 않음). 판정은 입력 지문(판정 버전·이름·카테고리·출처·주소·Wikidata·거리)이
          바뀐 쌍만 다시 묻는다. 모든 지역의 묻을 쌍을 모아 묶음으로 낸 뒤 함께 기다린다. 새로 물을 쌍은 실행당
          BATCH_PLACE_LINKS_MAX_PAIRS(기본 10만, 1 이상)까지다. 판정 모델은 보강과 같은 anthropic.batch.model이다
        → 프롬프트·도구·모델을 바꾸면 PlacePairJudge.VERSION을 올린다. 올린 실행은 모든 쌍을 다시 물어 키·상한·시간이
          모자라면 그 실행 동안 LLM 판정 합침이 풀린다. 키와 상한(대상 쌍 수 이상)을 확인하고 돌린다
        → 대표 행(PlaceLinkResolver): 같은 곳 묶음에서 검색에 나오는 행 → 언어판 → 관광공사 → 사진 → 보강 순.
          대표와 큰 장소는 검색에 나오고 구역 이름(관광특구)·음식 거리가 아닌 행만 된다(생성이 본 칸에 넣지 않는 행에
          합치면 묶인 곳이 사라진다). 딸린 일부는 큰 장소 묶음의 대표를 가리키되 딸린 쪽이 더 알려졌으면(공원 안의 타워) 둘 다 둔다.
          8행 넘는 같은 곳 묶음, 묶음 안 두 행을 다른 곳으로 판정한 묶음(본점과 다른 지점), 한 곳이 두 장소의 일부라는
          판정, 고리는 따르지 않는다
        → 대표 행 기록은 매번 지금 대상인 쌍 중 입력 지문이 맞는 판정으로 다시 계산하고 바뀐 행만 쓴다. 비활성이 됐거나
          역할·좌표·이름이 바뀐 행의 옛 판정은 쓰지 않는다(판정 행은 남아 다시 대상이 되면 그대로 쓴다).
          키가 없으면 묻지 않고 이것만 한다. 한 지역이 실패해도 다른 지역은 끝까지 처리하고 단계를 실패로 남긴다
        → 이 단계만: BATCH_PLACE_LINKS_ENABLED=true (BATCH_PLACE_LINKS_REGIONS=<지역들>, 비우면 전 지역)
            BATCH_ENRICH_ENABLED=false BATCH_FOURSQUARE_ENABLED=false BATCH_GATEWAYS_ENABLED=false
            BATCH_ROLE_BACKFILL_ENABLED=false BATCH_COMMONS_IMAGES_ENABLED=false BATCH_NAME_KO_OVERRIDES_ENABLED=false
            BATCH_TOURAPI_ENABLED=false BATCH_TOURAPI_IMAGE_BACKFILL=false BATCH_WIKIDATA_ENABLED=false
            BATCH_WIKIDATA_LANDMARKS_ENABLED=false. 앞의 임베딩 단계는 늘 돌아 미임베딩 행을 채운다
        → 첫 실행은 BATCH_PLACE_LINKS_MAX_PAIRS로 견본만 돌리고 "같은 장소 판정 분포"와 대표 행 기록 로그를 본다.
          요청당 입력 약 390토큰 + 시스템 프롬프트 캐시 읽기 약 1,400토큰, 출력 약 40토큰
        ※ 프롬프트는 라벨 표본 304쌍으로 골랐다(docs/eval-baseline.md "같은 장소 판정")
```

### v1 요청당 토큰 (2026-11-24, 표본 40곳 직접 호출 실측)

| 갈래 | 규칙을 user에 둔 이전 입력 | 지금(장소 입력 + 캐시 읽기) | 출력 |
|---|---|---|---|
| 국내 식당 | 945 | 108 + 837 | 42 |
| 국내 관광지 | 949 | 108 + 842 | 232 |
| 해외 식당 | 2,266 | 157 + 2,110 | 69 |
| 해외 관광지 | 1,996 | 151 + 1,846 | 282 |

모델 추정 입장료는 공식 원문으로 덮이기 전 값이 남은 국내 12곳(모두 공식 유료)에서 8곳을 무료(0)로, 3곳만 30% 안으로
맞혔다. 공식 원문이 있으면 원문 값을 쓰고(위 [1/4-공식 요금]), 없는 곳의 값은 일정 화면의 "예상" 금액으로만 쓰인다.

캐시 읽기가 입력 단가의 0.1배라 요청당 비용은 국내 식당 약 65%, 국내 관광지 약 37%, 해외 식당 약 73% 줄어든다
(캐시 쓰기는 갈래·묶음마다 한 번이라 뺐다). 같은 표본에서 규칙을 앞에 두자 체류시간이 짧게 나오는 쪽으로 이동했다
(이전끼리 ±25% 일치 0.90 → 이전·지금 0.45, 상점 60→40분·작은 산 150~180→120분). 응답 해석 실패 0건, 평판어·지역명
태그 0건은 같고, 역할은 규칙(일반 매장 → NOT_VISITABLE)을 더 따랐다. 이미 보강된 행은 다시 묻지 않아 이전 값이 남는다.

### 규모와 비용 (2026-10 실측, 한국 12개 도시)

- Foursquare 추출 약 23.8만(영문 체인 제외 후) → 비여행 카테고리 제외 후 약 18.2만(식음료 약 12.5만), TourAPI 약 4,400(법정동 코드 전환 후 증가)
- 첫 실행 약 $13(Batch 단가 $0.05/$0.25 per MTok 기준, count_tokens 실측. gpt-6-luna Batch 단가도 같다):
  식음료 약 $7.4(입력 929~1,239토큰·출력 평균 45토큰 × 12.5만) + 그 외 약 $5.5(입력 약 560·출력 약 240토큰 × 6.2만)
  + 임베딩 $0.3 미만. 이후 매달 신규분만 처리해 $2 미만. 보강은 1,000건씩 순차라 첫 실행은 하루 이상 걸릴 수 있다

## 핵심 파일

| 역할 | 파일 |
|---|---|
| 진입점 | `domain/place/batch/BatchJobRunner.java` |
| CSV 시딩 | `domain/place/batch/FoursquareSeeder.java` |
| TourAPI 관광지 시딩 | `domain/place/batch/TourApiSeeder.java` (관광공사 공공데이터, 관광지 커버리지 보완) |
| CSV 소스 추상화 | `domain/place/s3/FoursquareCsvSource.java`, `S3FoursquareCsvReader.java`(prod), 로컬 구현체(local) |
| 시딩 이력 | `domain/place/batch/PlaceSeedingHistory.java` (+ Repository) |
| 임베딩 생성 배치 | `domain/place/batch/EmbeddingBatchJob.java` |
| 임베딩 생성 추상화 | `domain/place/embedding/EmbeddingService.java` (interface) → `OpenAIEmbeddingService.java` (구현체) |
| 임베딩 텍스트 결합 | `domain/place/embedding/EmbeddingTextBuilder.java` |
| 벡터 저장/검색 추상화 | `domain/place/vector/PlaceVectorSearchService.java` (interface) → `PgVectorPlaceSearchService.java` (구현체, JdbcTemplate + pgvector `<=>`) |
| 태그/설명 보강 | `domain/place/batch/BatchEnrichScheduler.java` (`LlmBatchClient` → `global/llm/openai/OpenAIBatchAdapter`) |
| 마이그레이션 | `db/migration/V19__add_embedding_columns.sql` (embedding 컬럼+HNSW 인덱스), `V23__create_place_seeding_history.sql`, `V24__remove_places_unique_constraint.sql` |
| 인기도 매칭 | `domain/place/batch/WikidataSitelinksJob.java` (Wikidata SPARQL, CC0·무인증), 해외 이름 키 `OverseasNameKeys.java` |
| 대표 명소 적재 | `domain/place/batch/WikidataLandmarkSeeder.java` |
| 해외 관문 적재 | `domain/place/batch/GatewaySeeder.java` |
| 공용 사진 연결 | `domain/place/batch/CommonsImageJob.java` (Wikidata 대표 사진 → 위키미디어 공용 썸네일·저작자·라이선스), `V54__add_places_image_attribution.sql` |
| 해외 여행지 | `src/main/resources/destinations.json` → `domain/place/destination/Destinations.java` (추출기와 같은 파일·배정 규칙) |
| FSQ 추출 | `fsq-extractor/extract.py` (+ `test_extract.py`) |
| 설정 | `application-batch.yml` (`batch.foursquare.chunk-size=1000`, `batch.embedding.batch-size=100`, `batch.enrich.chunk-size=1000`, `batch.enrich.enabled` 기본 false, 모델은 `application.yml` `llm.routing.tasks.place-enrich-batch`) |

## 설계 특징 (검증됨)

- **API 호출과 DB 트랜잭션이 분리되어 있음**: `EmbeddingBatchJob.processBatch()`는 `embedBatch()`(외부 HTTP, 트랜잭션 없음) 호출 후 별도로 `storeBatch()`(`@Transactional`, DB-only batchUpdate)를 호출 — 외부 API 응답 대기 중 DB 커넥션을 잡고 있지 않음.
- **부분 실패 처리는 두 배치가 다름 (2026-11 코드 기준)**:
  - `BatchEnrichScheduler`는 **건별로 처리**한다. `processResults()`가 JSONL 결과를 한 줄씩 파싱해 성공 건은 즉시 `placeRepository.writeEnrichment(place)`(보강 컬럼만 바꾸는 UPDATE, 위 [3/4] 참고)로 커밋하고, 속성 보강 모드는 `writeAttributeClassification`으로 분류 컬럼만 쓴다. 성공분은 이어서 재임베딩하고 재임베딩에 실패한 것만 embedding을 비운다. 실패 건은 `failedIds`로 이번 실행에서 제외하고, 응답을 읽을 수 없거나 요청 오류인 장소는 `enrich_attempts`를 올린다. 청크 전체를 버리는 경우는 **제출/폴링/결과조회 HTTP 호출 자체가 실패**해 성공분이 애초에 없는 경우(`ChunkResult(0, size, allIds)`)로 한정된다. 제출·폴링은 `MAX_RETRIES=3` 지수 백오프도 갖췄다.
  - `EmbeddingBatchJob`은 **텍스트 생성 실패는 개별적으로 건너뛰지만**(`textBuildFailedIds`), OpenAI `embedBatch()` API 호출 자체가 (내부 재시도 3회 후에도) 실패하거나 응답 수가 불일치하면 그 배치(≤100건)를 통째로 실패 처리한다. 다음 실행 시 `embedding IS NULL` 조건으로 자동 재시도되므로 **데이터 누락은 없다**. 임베딩 API(text-embedding-3-small)는 단가가 매우 낮아 재요청 비용 영향도 미미하다.
- **동시 실행 보호는 인프라(ECS 스케줄) 레벨에만 의존**: 코드 레벨 분산 락은 없음. `upsertFoursquarePlace`(upsert)와 `embedding IS NULL` 조건 필터 덕분에 두 잡이 겹쳐도 데이터가 깨지진 않지만(idempotent), API 호출이 중복돼 비용이 늘 수 있음. ECS 스케줄이 이전 태스크 종료 전에 재실행되지 않도록 보장하는지는 인프라 설정 확인 필요.
- **SQL Injection 없음**: `PgVectorPlaceSearchService`가 `StringBuilder`로 SQL을 만들지만 모든 가변 값은 `?` 플레이스홀더 + `params.toArray()`로 바인딩됨. `upsertFoursquarePlace`도 `@Param` 네임드 파라미터 사용.
- **인터페이스가 구현체 1개뿐**: `EmbeddingService`/`PlaceVectorSearchService` 모두 구현체가 하나(`OpenAIEmbeddingService`, `PgVectorPlaceSearchService`). 주석에 "향후 Qdrant 등으로 전환 시 구현체만 교체" 의도가 적혀 있음 — 현재 규모에서는 오버엔지니어링일 수 있으나, 외부 API 의존성을 테스트에서 모킹하기 쉽다는 실익은 있음.

## 알려진 개선 후보 (아직 미반영, 우선순위 낮음~중간)

1. `EmbeddingBatchJob`의 `embedBatch()` API 실패 시 청크(≤100건)를 통째로 버리지 말고, 청크를 반으로 재분할해 재시도하거나 정상 응답분만 부분 저장 (재요청 비용 절감). 단, 임베딩 API 단가가 낮아 이득이 작고 회귀 위험이 있어 우선순위 낮음.
2. HNSW 인덱스 파라미터(`m=16, ef_construction=64`, pgvector 기본값)는 장소 데이터가 수십만 건 이상으로 커지면 재튜닝 필요 — 현재 규모에서는 문제 없음.
3. `BatchEnrichScheduler`/`OpenAIEmbeddingService`가 각각 자체 `HttpClient` + 재시도 로직을 들고 있어 코드 중복 — 공통 HTTP 재시도 유틸로 추출 가능.

---
_관련 문서: [`CLAUDE.md`](../../CLAUDE.md) (전체 프로젝트 개요), [`SERVICE_SPECIFICATION.md`](../../SERVICE_SPECIFICATION.md)_
