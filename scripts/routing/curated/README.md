# 수집 시간표(공개 GTFS가 없는 노선)

운영기관 웹·PDF 시간표에서 옮긴 노선이다. 나라 폴더(`jp/`·`kr/`) 안 JSON 하나가 운영기관 하나이고, `curated_gtfs.py`가
GTFS로 바꿔 `regions.json`의 `jp-curated`·`kr-curated` 피드로 싣는다. 지역 그래프마다 영역 안 운행만 남는다.

```json
{
  "id": "jp-shikokukisen", "country": "JP", "timezone": "Asia/Tokyo",
  "agency": {"name": "四国汽船", "url": "https://www.shikokukisen.com/"},
  "source": {"url": "<읽은 시간표 주소>", "checked": "2026-11-28", "level": "OPERATOR_WEB", "also": ["<보조 주소>"]},
  "valid": {"from": "2026-04-01", "to": "2027-03-31"},
  "stops": [{"id": "uno", "name": "宇野港", "lat": 34.4892, "lon": 133.9525}],
  "routes": [{"id": "uno-miyanoura", "name": "宇野－宮浦", "mode": "FERRY",
              "fare": {"adult": 300, "child": 150, "currency": "JPY"},
              "trips": [{"days": "daily", "stops": ["uno", "miyanoura"], "times": ["06:10-06:30"]}]}]
}
```

- `source.level`: `OPERATOR_WEB`·`OPERATOR_PDF`·`GOVERNMENT`·`SECONDARY`. 주소·확인한 날·수준이 없으면 싣지 않는다.
- `valid.to`가 없으면 확인한 날부터 183일만 싣는다. 끝난 시간표는 싣지 않는다. 다시 확인하면 `checked`와 기간을 고친다.
- `days`: `daily`·`weekdays`·`weekends`·`weekends_holidays`(공휴일 달력이 없어 주말만)·`mon,tue,…`·`dates:YYYY-MM-DD,…`.
  날짜 묶음은 그날 같은 노선의 정기 묶음을 대신한다.
- `times`: 두 정류장이면 `"출발-도착"`, 그보다 많으면 정류장마다 `"06:10,06:40,07:05"`. 자정 뒤는 `24:10`처럼 쓴다.
- `fare.adult`는 GTFS 요금(`fare_attributes`)이 되어 경로 요금으로 나간다(`PUBLIC_DATA`). 어린이·차량 요금은 기록만 한다.
