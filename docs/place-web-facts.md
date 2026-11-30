# 장소 웹 정보 수집·보강

장소마다 공식 홈페이지·관광기관 페이지를 찾아 영업시간·휴무·마지막 입장·입장료·예약·주차·메뉴·가격대·전화·사진 후보를 모으고,
출처와 확인 수준을 붙여 places에 반영한다. 나라·언어에 묶인 코드는 라벨 규칙(`pipeline/web/facts.py`)과 호스트 표
(`pipeline/web/web_hosts.tsv`)뿐이다.

## 흐름

```
[CrawlWeb] place-pipeline  python -m pipeline.web.run   (Python, 장소 DB에 직접 쓴다)
  대상     --queue: 증분 대기열(place_web_status 상태·다음 시각·빠진 사실, docs/place-collection-cycle.md). 수집 주기(pipeline.cycle)가
           이 방식으로 부른다. --order priority·sample·--ids는 측정·재현용이다
  주소     db(FSQ 웹사이트) · overture/fsq(place_source_refs → 원천 스냅샷) · wikidata(P856) · osm(같은 QID의 website)
           · wikivoyage(같은 QID 목록의 url) · claim(관광공사 detailCommon2 homepage, Java TourApiDetailJob이 남긴 사실)
           → canonical(추적 쿼리 제거) → 종류 OFFICIAL·TOURISM·REFERENCE·LISTING·WIKI·SNS(url_hosts.tsv + web_hosts.tsv)
           원천 스냅샷 전화번호는 phone 사실로 남기고 검색어·이름 확인에 쓴다. 영어 이름은 Wikidata 라벨로 붙인다
           · naver_local(한국, NAVER API HUB 지역 검색에서 같은 이름 100m 안 업체의 홈페이지, 주소도 페이지도 없는 장소만)
           새 스냅샷 판이 들어오면 수집 주기 snapshots 작업이 모든 장소를 그 판과 다시 맞춘다(수집 대상이 된 장소만이 아니다)
  사이트   python -m pipeline.web.sites --site jalan: 시·구마다 장소 목록을 싣는 사이트의 목록 페이지(sitemap → 시·구 → 쪽)에서
           이름과 상세 주소를 모아, 주소의 시·구가 같은 카탈로그 장소와 이름 키가 같으면 site:<이름>으로 잇는다. 장소마다 검색하지 않고
           목록 몇 장으로 그 지역 여러 곳의 상세 주소를 얻는다. 지역 하나를 마칠 때마다 batch_cursors(site:<이름>)에 남겨 이어서 돈다
  검색     영업시간이 없고, 아직 받지 않은 후보 페이지도 없는 장소(공식 주소가 깨졌거나 사실이 없는 장소 포함).
           search.Router가 나라별 순서로 묻고 결과가 나온 공급자 --search-fanout곳(기본 2)의 결과를 합쳐 같은 주소는 한 번만 둔다
           한국 naver_api → kakao_web → naver_blog → kakao_blog → brave_api → ddg, 일본 naver_api → brave_api → ddg
           (카카오·네이버 블로그는 일본 장소에 한국어 블로그만 돌려준다) (나라 설정 search.providers, naver_*는 NAVER API HUB). 키가 필요한 API는 키가 있을 때만 쓴다. 결과 페이지 공급자는 검색 주소를
           robots.txt가 허용할 때만 쓴다(DuckDuckGo html판만 허용, 결과 링크 uddg에서 원래 주소를 꺼낸다)
           1차 질의는 현지어 이름 + 지역(주소의 시·구), 공식·관광기관·참고 후보가 없으면 "전화번호"를 더한다. 로마자 이름뿐인
           일본 장소는 Wikidata 일본어 라벨로 묻는다. 받은 페이지로도 빠진 사실이 남으면 2차로 그 사실 낱말을 붙인다
           (영업시간/営業時間·메뉴/メニュー·입장료/入場料, 먹는 곳은 메뉴, 관람하는 곳은 입장료만) → 다시 받기·추출.
           공급자 상태는 search_provider_state(OK·BLOCKED·AUTH_REQUIRED, 막힐 때마다 쉬는 시간 6시간부터 두 배), 하루 사용량은
           api_call_usage(search:<공급자>)에 남긴다. CAPTCHA·봇 확인(Google /sorry/, DDG anomaly)은 넘기지 않고 그 공급자를 쉬게
           한다. 결과(제목·설명 포함)는 web_search_results에 180일 남겨 다시 묻지 않고, 차단은 캐시하지 않는다.
           --search-limit은 실제로 보낸 질의 수 상한이다
  주체     검색·사이트 목록으로 확정한 연결은 subject.py가 페이지 주체를 다시 본다. 제목 첫 조각이 딸린 시설(○○공영주차장),
           주변 업체(○○ 근처 한의원), 이름과 떨어진 다른 시설(芦ノ湖 成川美術館), 장소에서 열린 행사, 음식점이 아닌 장소의 음식점 글이거나,
           제목에 이름이 없는데 전화·우편번호도 없거나, 주소 표지 줄이 다른 시·구만 가리키면 거절한다. 여러 곳 묶음 글은 사실을 쓰지 않는
           후보로 두고, 한 페이지가 다른 지역 장소 여럿에 확정되면 제목 주체가 아닌 장소를 거절한다. 거절 사유는 reject_reason에 남긴다.
           낱말은 subject_words.tsv
  받기     robots.txt(하루 캐시, 5xx·닿지 않음은 ROBOTS_ERROR로 금지·실패 대기) · 호스트당 2초 간격
           · 이름을 한 번 풀어 공인 주소만 남기고 그 IP로 바로 연결한다(TLS는 원래 호스트 이름으로 확인). 리다이렉트·사진 확인·
             렌더링 하위 요청마다 다시 확인한다. 렌더링은 모든 요청을 이 연결로 대신 받아 Chrome이 이름을 다시 풀지 않는다
           · PDF(메뉴판·요금표·안내문)는 글자 층을 앞 8쪽까지 읽어 HTML과 같은 판정·추출에 넣는다(pdf.py). 스캔 그림뿐인 PDF는 읽지 않는다
             (리다이렉트는 브라우저에 302로 돌려 다음 요청에서 다시 확인, 서비스 워커 차단) · 3MB·30초 상한, 압축은 풀린 크기로 상한
           · ETag/Last-Modified 조건부 요청 · Shift_JIS/EUC-JP/CP949 판독 · 스크립트로만 그리는 페이지는 headless Chrome(--render)
           · 첫 페이지에서 읽은 사실로 빠진 것(영업시간·입장료·메뉴·사진)을 정하고, 같은 사이트의 그 사실 링크(이용안내·料金·
             メニュー·ギャラリー…)부터 4개까지 따라간다. 메뉴에 "이용안내" 라벨만 있는 페이지도 따라간다
           · 네이버 블로그 글은 본문을 iframe 밖에 싣는 모바일 주소(m.blog.naver.com)로 받는다
  확인     match.py: 이름(원문·한국어·괄호 밖·띄어 쓴 낱말)이 제목·머리말·JSON-LD 이름에 있거나 본문 이름 + 전화·우편번호.
           안내 사이트는 제목·머리말만, 체인 본사(같은 호스트 5곳 이상)는 지점 이름이 머리말에 있어야 한다.
           제목 첫 조각이 다른 회사이고 장소 이름이 위치 수식어("近江町市場の鮮魚専門店")로만 나오면 확정하지 않는다.
           원천이 준 주소는 점수 0.4 이상이면 확정. 검색·사이트 목록으로 찾은 주소는 이름 확인에 더해 주소 낱말(도로명·동·町名)·
           전화·우편번호가 본문에 맞아야 확정하고(장소 고유 사이트·관광기관은 시·구 이름이라도), 아니면 REJECTED.
           같은 이름의 다른 지점·다른 지역 가게를 막는다.
           검색 결과에서 장소 3곳 이상에 나온 호스트는 안내 사이트(LISTING)로 낮추고 그 사실의 수준도 함께 낮춘다
  추출     facts.py: JSON-LD(openingHoursSpecification·telephone·priceRange) → 라벨 줄(営業時間·開館時間·이용시간…).
           영업시간은 hours.py가 라벨 뒤 덩어리(다음 사실 라벨 전까지 여러 줄)와 라벨 없는 요일 표(요일 | 시각 3줄 이상)를 읽는다:
           요일 묶음(平日·土日祝·주말·매일·Mon-Fri·月火水木金), 공휴일·祝前日(요일 아님), 오전·오후·朝·夜·AM/PM 앞뒤 표기, より·まで·
           부터·까지·from~to, 개점~폐점, 휴무 표기(앞뒤), 휴게·브레이크 타임(창을 나눈다), 점심·저녁 창, 자정 넘김, 24시간.
           약관·개인정보·고객센터·사무실·임시 변경 공지의 시간은 쓰지 않는다. 메뉴는 한 줄 "이름 가격"이나 이름 줄 다음 가격 줄.
           LLM은 쓰지 않는다.
           값마다 근거 줄을 evidence로 남긴다. 페이지를 다시 읽으면 그 페이지의 규칙 값을 바꾸고 읽히지 않은 필드는 대체됨으로 둔다.
           페이지에 적힌 가장 최근 연도가 올해보다 3년 넘게 앞서면 값에 stale을 단다
  사진     출처별로 쓰는 방식을 자동으로 정한다(사진마다 사람이 승인하지 않는다)
           · 위키미디어 공용(좌표 300m 안, 파일 이름에 장소 이름) 자유 라이선스, 관광공사 공공누리 1·3유형 → SERVE
           · 확인된 공식·관광기관 페이지의 og:image·JSON-LD image → PREVIEW(사이트가 공유용으로 내건 대표 이미지, 출처 = 사이트)
           · NAVER API HUB 이미지 검색 결과 중 그 장소의 확인된 공식·관광기관 사이트 호스트에 있는 그림 → PREVIEW(다른 호스트 그림은 버린다)
           · 확인된 참고·안내 사이트의 대표 이미지, 이름이 alt에 든 큰 img, 공식·관광기관 갤러리 페이지의 큰 img → CANDIDATE
             (보여 주지 않음). 따라간 하위 페이지 사진도 본다. img는 srcset·data-srcset·data-src·picture·배경 그림·사진 링크까지 읽는다
           앞 64KB만 받아 형식·크기 확인(400px 미만 TOO_SMALL, 깨진 주소 BROKEN). 원본 파일은 저장하지 않는다
  다시     사실이 있는 페이지 30일, 그 밖 90일, 실패 1·7·30일. 추출 규칙을 바꾸면 EXTRACTOR_VERSION을 올려 받은 페이지를 다시 읽는다.
           판정하지 않은 연결(새 연결·무효화로 돌린 연결)이 있는 페이지는 조건부 요청 없이 다시 받는다

[RunBatch] BatchJobRunner (Java)
  [2/4-사진]    CommonsImageJob — Wikidata 대표 사진(P18)이 먼저다
  [2/4-웹 사실] PlaceWebFactJob (batch.web-facts.enabled, 기본 켜짐, 외부 호출 없음) — 출처별 사실을 places에 반영.
                사진 없는 장소에 SERVE → PREVIEW(batch.web-facts.preview-images) 순으로 대표 사진을 붙이고, PREVIEW를 쓴 장소에
                SERVE가 생기면 바꾼다. 장소 3곳 이상이 함께 쓰는 이미지와 가로가 세로의 3배를 넘는 띠 배너는 고르지 않는다.
                장소마다 보여 줄 사진 6장의 순서(place_images.display_rank, 대표 사진이 1번)를 정하고 상세 조회(images)가 그 순서를 쓴다
  [3/4]         BatchEnrichScheduler — 웹에서 확인한 입장료(admission_fee_source)는 모델 추정으로 덮지 않는다
  [1/4-무효화]  PlaceInvalidationJob — 이름·분류가 바뀐 장소는 웹 사실을 거두고 웹에서 쓴 영업시간·입장료·홈페이지·사진을 지운다
```

## 저장 (V74)

| 표 | 내용 |
|---|---|
| `web_pages` | 주소당 한 행. 상태·HTTP 상태·최종 주소·ETag·Last-Modified·본문 해시·발췌(text_excerpt, 사실 줄 먼저)·구조화 값(structured: JSON-LD 종류·og:image·추출 규칙 버전)·다음 받을 시각 |
| `place_web_sources` | 장소 ↔ 페이지. 종류·찾은 곳·이름 점수·CANDIDATE/CONFIRMED/REJECTED |
| `place_web_status` | 장소마다 주소 찾기·검색 시각과 다음 주소 찾기 시각 |
| `web_search_results` | (공급처, 질의) → 결과. OK·EMPTY만 남긴다 |
| `place_fact_claims` | (장소, 필드, 출처 주소, 방법)당 한 행. 값·출처 종류·근거·관측 시각·대체 시각 |
| `place_images` | 사진 후보. 출처·쓸 수 있는 방식(SERVE·PREVIEW·CANDIDATE)·라이선스·작성자·크기·근거·상태·보여 줄 순서 |
| `api_call_usage` | (공급처:기능, 날짜) → 호출 수. TourAPI 기능별 한도, 검색 공급자 하루 상한 |
| `batch_cursors` | 변경 목록(areaBasedSyncList2) 같은 이어 읽기 위치 |
| `place_events` | 관광공사 축제·행사(기간·개최지·연결된 장소) |
| `search_provider_state` | 검색 공급자 상태(OK·BLOCKED·AUTH_REQUIRED)·쉬는 기한·연속 차단 수 |
| `places` | `website_url`·`phone`·`admission_fee_source`·`tourapi_common_at`·`tourapi_images_at` 추가, `opening_hours_source`에 site·tourism·reference·listing 추가 |

## 확인 수준과 반영 규칙 (`WebFacts`, `PlaceWebFactJob`)

| 등급 | 수준 | 출처 | 영업시간 출처 값 | 화면 | 생성기 |
|---|---|---|---|---|---|
| 공식확인 | 3 | 장소 공식 사이트 | site | 확인됨 | 쓴다(낡아도) |
| 공식확인 | 2 | 관광기관·지자체 페이지, 관광공사 원문 | tourism · official | 확인됨 | 쓴다(낡아도) |
| 공개정보 | 1 | 참고 사이트(hotpepper·gnavi·retty·jalan·rurubu·japan-guide·diningcode·siksinhot·mangoplate) | reference | 미확인 | 한 곳이어도 최신이면 쓴다 |
| 참고 | 1 | 그 밖 안내·예약 사이트 | listing | 미확인 | 서로 다른 최신 사이트 두 곳이 같은 값일 때만 |
| 추정 | 0 | 모델 추정 | (빈 값) | 미확인 | 영업시간·가격으로 쓰지 않는다 |
| 미확인 | - | 값 없음 | - | - | 열림 가정 |

- 두 출처 일치 규칙은 수준 1에만 남기고, 수준 2·3은 출처 하나로 쓴다. 필드 종류(영업시간·휴무·입장료)마다 같은 규칙이다.
- 같은 수준이면 여러 페이지가 일치한 값, 최근 관측 순이다. 웹 페이지 값은 코드 규칙으로만 읽고 LLM을 쓰지 않는다.
- 웹 출처가 아닌 영업시간은 수준이 높을 때만 덮는다. 관광공사 원문은 공식 사이트만 덮는다.
- 웹이 쓴 영업시간·입장료는 매 실행 남은 사실로 다시 정하고, 사실이 거둬지거나 수준이 원문보다 낮아지면 `attributes.official`에서 다시 만든 관광공사 값으로 되돌린다. 원문도 없으면 지운다. 휴무를 다른 출처에서 합치면 낮은 수준으로 표시한다.
- 달 범위가 시각 앞에서 한 기간만 정한 시간(`partial`)과 부속 시설(숍·식당·주차장) 시간은 쓰지 않는다.
- 휴무 요일은 계절·달 예외가 붙으면 쓰지 않는다. 격주·첫째 주·공휴일 휴무는 매주 휴무로 쓰지 않는다.
- 값이 없는 요일은 적지 않아 판독 불가(열림 가정)로 남긴다.
- 입장료: 한국은 원화(`admission_fee`), 해외는 현지 통화(`admission_fee_local`·`admission_currency`)만. 관광공사 상세를 본 한국 장소는 공식 사이트 값만 덮는다.
- 홈페이지·전화도 확인된 공식 페이지·전화 사실이 없어지면 지운다. 수집 실패로는 사실을 거두지 않는다.
- 마지막 입장·예약·주차·메뉴·가격대·소개는 `place_fact_claims`에만 있다(생성기 반영은 후속).

## 일반 검색 실험

같은 질의를 정직한 User-Agent로 보냈다. CAPTCHA·프록시·IP 우회·User-Agent 위장은 쓰지 않았다. 결과 페이지를 쓰려면 그 검색 주소를
robots.txt가 허용해야 한다.

| 공급처 | robots.txt(검색 주소) | 결과 |
|---|---|---|
| 카카오 웹·블로그 검색 API | 공식 API | 한국어 질의 대부분 결과, 일본어 질의는 절반 남짓 결과 없음 |
| DuckDuckGo html판 | 허용 | 결과는 쓸 만하나 몇 번 뒤 봇 확인(202 anomaly)으로 막힌다 |
| 네이버·다음·Bing·Yahoo! JAPAN·Google·Seznam 결과 페이지 | 금지 | 쓰지 않는다 |
| Mojeek·Qwant·Yandex·Startpage·Ecosia·Marginalia | - | 사람 확인·403·관련 결과 없음 |

## 운영

- 수집 단계는 FSQ 추출(`fsq-extractor`)처럼 Python 이미지로 배치 앞에 돈다. 필요 env: 장소 DB 접속(`WEB_DSN`), 한국은 `TOUR_API_SERVICE_KEY`.
- `requirements-web.txt`(psycopg·playwright)는 수집 이미지에만 넣는다. 렌더링은 `--render`일 때만 Chrome을 띄운다.
- 운영 첫 실행 전: `--limit`으로 나라당 수백 곳만 돌리고 `link.*`·`claim.*`·`page.*` 요약을 본다.
- 되돌리기: `batch.web-facts.enabled=false`로 반영을 멈추고,
  `UPDATE places SET opening_hours = NULL, opening_hours_source = NULL WHERE opening_hours_source IN ('site','tourism','listing')`,
  `UPDATE places SET admission_fee = NULL, admission_fee_local = NULL, admission_currency = NULL, admission_fee_source = NULL WHERE admission_fee_source IS NOT NULL`
  (덮어쓴 모델 추정은 남아 있지 않아 그 장소는 입장료 없이 생성된다), 웹 사진은 `image_url IN (SELECT url FROM place_images)`이고 `image_wikidata_id IS NULL`인 행만 지운다.

## 측정 (2026-11-28, 로컬 평가 DB, 운영 미반영)

평가 DB: 한국 `trip_enrich_kr`(trip_prodcopy 복사), 일본 `trip_jp_enrich`(trip_jp_identity5 복사). 대상은 기록 재생 일정(한국 51건 `eval-records/b43/r10`, 일본 45건 `eval-records/jp15/rec`)이 쓴 장소 585곳·383곳이다. 기준선은 같은 jar·같은 행으로 다시 잰 base3다.

| | 한국 | 일본 |
|---|---|---|
| 원천 데이터에 주소가 있던 장소 | 163 (28%) | 254 (66%) |
| 검색으로 후보를 찾은 장소 | 421 (네이버) | 30 (Yahoo, 35회 뒤 차단) |
| 받은 페이지 OK / robots 금지 / HTTP 오류 / 실패 | 1,010 / 59 / 58 / 28 | 414 / 14 / 47 / 23 |
| 사실을 하나 이상 얻은 장소 | 505 | 364 |
| places 영업시간 있는 장소 | 96 → 153 | 0 → 90 |
| 홈페이지 / 전화 | 0 → 110 / 0 → 120 | 0 → 145 / 0 → 87 |
| 사진 있는 장소 | 247 → 250 | 0 → 136 (공용 P18 배치 포함, 좌표 검색 7) |
| 재생 스텝 중 영업시간 있는 스텝 | 229/945 → 303/942 | 10/645 → 127/639 |
| 식당 스텝 영업시간 | 13 → 32 | 0 → 28 |
| 영업시간 미확인 위반 | 44 → 42 | 47 → 34 |
| HARD 위반 | 0 → 0 | 6 → 6 |

- 검색(네이버, 원천의 확인된 공식 사이트 34곳이 정답): 1위가 정답 19(56%), 5위 안 20(59%), 첫 공식 후보가 오답 7(21%), 공식 후보 없음 8. 오답은 받은 페이지의 이름 확인에서 걸러야 해서 검색 결과만으로 확정하지 않는다.
- 검색 결과에서 장소 3곳 이상에 나온 호스트(예약·업체 정보·백과 사이트) 93건을 안내 사이트로 낮췄다. 한 곳에서만 나온 안내 사이트 영업시간·휴무 77건(입장료도 같은 규칙)은 생성기에 반영하지 않았다(광장시장 2017년 글의 "기본 9~18시, 일요일 휴무"가 먹자골목 23시 영업을 가린 사례).
- 저장된 사진 주소 표본(한국 150건): 모두 열림, 평균 폭 939px. 공식 사이트 사진 후보는 한국 352건 중 깨짐 14·작음 17.
- 처리량(작업 스레드 6, 호스트당 2초): 일본 383곳 1,067초(요청 1,458, 82MB), 한국 585곳 1,464초. 장소당 요청 약 3.8건·받은 양 약 215KB, 새 표 저장 약 10KB.
- 한국 TourAPI 시도 10곳: 22,175곳(사진 약 85%). 일본 전국 카탈로그: 1,157,751행(47 도도부현, 반경 밖 685,038행).

## Phase 5로 넘길 것 (사실은 저장만 한다)

- 영업시간이 일정과 부딪힐 때 같은 역할·가까운 대체 장소 제안(지금은 검사가 SOFT 안내만 낸다)
- 마지막 입장(`last_entry`): 마감 전 도착 기한에 반영
- 예약(`reservation`): 예약 필요 장소를 일정 안내·검사에 반영
- 메뉴·가격대(`menu`·`price_range`): 끼니 고르기와 비용 추정에 반영
- 주차(`parking`): 자동차 일정의 도착 지점·비용에 반영
- 위 제약을 수리 분기가 아니라 하루 배치안 점수(`DayScore`)와 함께 푸는 통합 최적화

## 남은 위험·결정할 것

- DNS rebinding: `check_public`으로 주소를 확인한 뒤 urllib·Chrome이 다시 이름을 푼다. 확인한 IP로 바로 연결하지 않아 두 번째 풀이에서 사설 주소로 바뀌는 경우는 막지 못한다. 렌더링은 하위 요청·리다이렉트마다 확인하고 서비스 워커를 막지만 같은 한계가 있다. 수집기는 VPC 안 메타데이터 주소에 닿지 않는 별도 네트워크에서 돌린다.
- 출처 미상 영업시간(옛 Google·FSQ 값)을 웹 값이 덮은 뒤 그 사실이 거둬지면 원래 값은 되살리지 않고 비운다(관광공사 원문만 되살린다).
- 공식 사이트 사진(CANDIDATE)은 보여 주지 않는다. 한국 315곳·일본 139곳에 후보가 있고, 보여 줄지(직접 링크·출처 표시)는 정해야 한다.
- 검색 공급자: Yahoo! JAPAN은 분당 7회 수준에서 막혀 일본 전국 검색에는 쓸 수 없다. 네이버도 대량(한국 15만 질의 규모)은 확인하지 않았다. 일본은 원천 주소(Overture·FSQ·Wikidata·OSM)가 66%라 검색 의존이 낮다.
- 운영 저장: 발췌(text_excerpt) 포함 장소당 약 10KB라 한·일 39만 곳이면 약 4GB다. 운영 RDS(20GB)에는 사실·연결·사진 표만 두고 발췌·검색 결과는 수집 쪽 DB에 두는 편이 맞다.
