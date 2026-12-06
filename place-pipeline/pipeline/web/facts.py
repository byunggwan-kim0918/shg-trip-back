"""
페이지에서 방문 사실을 코드로 읽는다(JSON-LD → 라벨 붙은 줄). 읽은 값마다 근거 줄을 함께 남긴다.

값 형식(place_fact_claims.value, Java WebFacts·PlaceWebFactJob이 같은 형식을 읽는다):
  opening_hours  {"days": {"mon": [[540, 1020]], ..., "sun": []}, "seasonal": bool, "partial": bool}
                 분 단위, 한 요일에 여러 창(점심·저녁, 휴게 시간으로 나뉜 창), 빈 목록은 휴무, 없는 요일은 모름. partial은 한 기간(달)의 시간만 있어 반영하지 않는다
  closed_days    {"days": ["mon"], "none": bool, "irregular": bool, "seasonal": bool}  조건 없는 매주 휴무만 days에 넣고,
                 계절·달 예외가 붙으면 seasonal이라 반영하지 않는다
  last_entry     {"minute": 990} 또는 {"before_close": 30}
  admission_fee  {"amount": 500, "currency": "JPY", "free": bool, "label": "大人"}
  check_in       {"opens": 900, "latest_arrival": 1380}
  visit_duration {"min_minutes": 45, "max_minutes": 60}
  reservation    {"required": bool}
  parking        {"available": bool}
  phone          {"number": "075-551-1234"}
  price_range    {"min": 1000, "max": 1999, "currency": "JPY"} 또는 {"text": "¥¥"}
  menu           {"items": [{"name": "ラーメン", "price": 900}], "currency": "JPY"}
  description    {"text": "...", "lang": "ja"}
확신이 없으면 값을 만들지 않는다. 멀쩡한 장소를 휴무로 빼는 것이 모르는 것보다 나쁘다.
"""
from __future__ import annotations

import re
from dataclasses import dataclass

from .. import countries
from . import hours

DAYS = ("mon", "tue", "wed", "thu", "fri", "sat", "sun")
DAY_MINUTES = 24 * 60
MAX_EVIDENCE = 200
MAX_MENU_ITEMS = 12

_DAY_NAMES = {
    "月": 0, "火": 1, "水": 2, "木": 3, "金": 4, "土": 5, "日": 6,
    "월": 0, "화": 1, "수": 2, "목": 3, "금": 4, "토": 5, "일": 6,
    "mon": 0, "tue": 1, "wed": 2, "thu": 3, "fri": 4, "sat": 5, "sun": 6,
    "monday": 0, "tuesday": 1, "wednesday": 2, "thursday": 3, "friday": 4, "saturday": 5, "sunday": 6,
    "mo": 0, "tu": 1, "we": 2, "th": 3, "fr": 4, "sa": 5, "su": 6,
}
# 숫자 뒤의 月·日은 날짜(4月·15日)라 요일로 읽지 않는다.
_JA_DAY = r"(?<!\d)[月火水木金土日](?:曜日?|曜)?"
_JA_DAY_STRICT = r"[月火水木金土日]曜日?"
_KO_DAY = r"[월화수목금토일]요일"
_EN_DAY = r"(?:mon|tue|wed|thu|fri|sat|sun)[a-z]*\.?"

HOURS_LABEL = re.compile(
    r"営業時間|開館時間|開園時間|拝観時間|参拝時間|入館時間|入園時間|開場時間|利用時間|開門時間|観覧時間|"
    r"이용\s*시간|관람\s*시간|운영\s*시간|영업\s*시간|개방\s*시간|입장\s*시간|"
    r"opening hours|business hours|hours of operation|open hours|^\s*hours\s*(?:[:：|]|$)", re.I)
CLOSED_LABEL = re.compile(
    r"定休日|休館日|休園日|休業日|休場日|休日|"
    r"휴관일|휴무일|휴관|휴무|정기\s*휴일|쉬는\s*날|휴장일|closed on|regular holiday|^\s*closed\s*(?:[:：|]|$)", re.I)
LAST_ENTRY_LABEL = re.compile(
    r"最終入館|最終入場|最終入園|最終受付|受付終了|入館は|入場は|入園は|ラストオーダー|L\.?\s?O\.?|"
    r"입장\s*마감|매표\s*마감|발권\s*마감|입장은|라스트\s*오더|last admission|last entry|last order", re.I)
FEE_LABEL = re.compile(
    r"入館料|入場料|拝観料|観覧料|入園料|参拝料|料金|"
    r"입장료|관람료|이용료|입장\s*요금|관람\s*요금|요금|admission|entrance fee|fee", re.I)
_ADULT = re.compile(r"大人|一般|成人|高校生以上|大学生以上|おとな|성인|어른|일반|대인|adults?", re.I)
_NOT_ADMISSION = re.compile(r"駐車|駐輪|レンタル|貸出|体験|ガイド|プログラム|教室|会費|年間|団体|"
                            r"주차|대여|렌탈|체험|프로그램|강습|회비|연간|단체|parking|rental|annual|group", re.I)
_FREE = re.compile(r"無料|입장\s*무료|무료|free(?: of charge| admission)?", re.I)
_NO_CLOSED = re.compile(r"年中無休|無休|休館日なし|休みなし|なし|연중\s*무휴|무휴|휴무\s*없음|없음|open daily|open every day|"
                        r"no closing days|no regular holidays?|open all year", re.I)
_IRREGULAR = re.compile(r"不定休|臨時|第[一二三四1-4１-４]|隔週|祝日の場合|祝日の翌|부정기|격주|첫째|둘째|셋째|넷째|"
                        r"공휴일인 경우|irregular", re.I)
_SEASONAL = re.compile(r"夏期|冬期|夏季|冬季|期間|シーズン|\d{1,2}月|하절기|동절기|하계|동계|\d{1,2}\s*월|summer|winter|season",
                       re.I)
_RESERVATION_REQUIRED = re.compile(r"要予約|完全予約制|予約制|予約必須|事前予約が必要|予約が必要|事前予約制|"
                                   r"사전\s*예약\s*필수|예약\s*필수|사전\s*예약제|예약제|예약\s*필요|reservations? required", re.I)
_RESERVATION_NOT_NEEDED = re.compile(r"予約不要|예약\s*불필요|no reservations? (?:needed|required)", re.I)
_PARKING = re.compile(r"駐車場|주차장|주차|parking", re.I)
_PARKING_NO = re.compile(r"なし|無し|無|ありません|不可|없음|불가|없습니다|no parking|not available", re.I)
_PARKING_YES = re.compile(r"あり|有り|有|台|가능|있음|무료|유료|available|spaces", re.I)
_PHONE = re.compile(r"(?:TEL|Tel|tel|電話|전화|☎|📞)\s*[:：]?\s*(\+?\d[\d\-‐ー−() ]{7,16}\d)")
_RANGE = hours.RANGE
_BEFORE_CLOSE = re.compile(r"(?:閉館|閉園|閉場|閉門|終了|마감|폐장|폐관)\s*(?:の|\s)?\s*(\d{1,3})\s*分\s*前|"
                           r"(\d{1,3})\s*분\s*전|(\d{1,3})\s*minutes? before closing", re.I)
# 라벨 앞에 붙으면 장소 본체가 아니라 안의 가게·식당·주차장 시간이다.
_SUBFACILITY = re.compile(r"ショップ|売店|レストラン|カフェ|食堂|喫茶|駐車場|駐輪場|窓口|ストア|ラウンジ|事務所|お問い?合わせ|"
                          r"매점|식당|카페|주차장|매표소|기념품|사무실|사무국|상담|고객\s*센터|콜\s*센터|\bCS\b|shop|store|restaurant|caf[eé]|parking|lounge", re.I)
# 라벨 낱말 안의 "期間"은 계절 표기가 아니다.
_SEASON_FREE_LABEL = re.compile(r"営業期間|開館期間|開園期間|운영\s*기간")
_MONTH_SCOPE = re.compile(r"\d{1,2}\s*月|\d{1,2}\s*월|夏期|冬期|夏季|冬季|하절기|동절기")
@dataclass(frozen=True)
class Currency:
    """통화마다 다른 금액 표기·상식 범위. 나라 설정(countries/*.json)은 통화 코드만 고르고 규칙은 여기 한 곳에 둔다."""
    money: re.Pattern
    symbols: re.Pattern
    max_admission: int
    menu_floor: int


CURRENCIES = {
    "KRW": Currency(re.compile(r"(\d[\d,]{2,8})\s*원|₩\s*(\d[\d,]{2,8})"), re.compile(r"₩|원"), 200_000, 1000),
    "JPY": Currency(re.compile(r"(?:¥|￥|\{\{JPY\|)\s*(\d[\d,]{1,6})|(\d[\d,]{1,6})\s*円"), re.compile(r"[¥￥円]|\{\{JPY"), 30_000, 100),
    "TWD": Currency(re.compile(r"(?:NT\$|NTD|新臺幣|新台幣)\s*(\d[\d,]{1,6})|(\d[\d,]{1,6})\s*元"), re.compile(r"NT\$|NTD|元"), 10_000, 30),
}


def currency_of(country):
    """나라 설정의 통화 코드. 설정이 없는 나라는 None이라 금액 사실을 만들지 않는다."""
    config = countries.get(country)
    return config.currency if config and config.currency in CURRENCIES else None
_DAY_ANY = re.compile(rf"{_JA_DAY}|{_KO_DAY}|\b{_EN_DAY}", re.I)
_PRICE_ONLY = re.compile(r"^(?:¥|￥|₩)?\s*(\d[\d,]{2,6})\s*(?:円|원)?\s*(?:[（(]\s*税(?:込|別|抜)\s*[)）])?$")
_MENU_LINE = re.compile(r"^(?P<name>[^\d|:：¥￥]{2,24}?)\s*[|:：…\.\s]\s*(?:¥|￥)?\s*(?P<price>\d[\d,]{2,5})\s*(?:円|원)?(?:\s*[（(]税込[)）])?$")
_PRICE_RANGE = re.compile(r"(?:予算|価格帯|가격대|평균\s*가격|budget)\s*[:：|]?\s*(?:¥|￥|₩)?\s*(\d[\d,]{2,6})\s*(?:円|원)?\s*"
                          r"[~〜～\-–]\s*(?:¥|￥|₩)?\s*(\d[\d,]{2,6})", re.I)


@dataclass
class Claim:
    field: str
    value: dict
    method: str
    evidence: str


def normalize(text):
    """전각 숫자·기호를 반각으로, 겹친 공백을 하나로. 일본 사이트의 "９：００～１７：００"를 같은 규칙으로 읽는다."""
    text = hours.normalize(text).replace("時半", "時30分")
    return re.sub(r"\s+", " ", text).strip()


# 이보다 오래된 연도만 적힌 페이지는 낡은 글로 본다(지난 공지·블로그 글). 공식·관광기관이 아닌 값은 반영에서 뺀다.
STALE_AFTER_YEARS = 3
_YEAR = re.compile(r"(?<!\d)(20[0-3]\d|19[89]\d)\s*(?:年|년|[./-]\s*\d{1,2}[./-])")


def page_year(page):
    """페이지에 날짜로 적힌 가장 최근 연도. 없으면 None."""
    years = [int(m.group(1)) for line in page.lines[:400] for m in _YEAR.finditer(normalize(line))]
    return max(years) if years else None


def extract(page, country=None, role=None, today_year=None, *, category=None):
    """today_year를 주면 낡은 페이지의 값에 stale을 단다."""
    claims = _extract(page, country, role)
    category_leaf = (category or "").rsplit(">", 1)[-1].strip().lower()
    if category_leaf in {"neighborhood", "historic district", "street"}:
        claims = [claim for claim in claims if claim.field not in ("opening_hours", "closed_days", "last_entry")]
    year = page_year(page)
    if today_year and year and year < today_year - STALE_AFTER_YEARS + 1:
        for c in claims:
            c.value["stale"] = True
    return claims


_CHECK_IN = re.compile(r"^\s*(?:check[ -]?in|チェックイン|체크인|入住(?:時間|時段)?)(?=\s|[：:|從自0-9]|$)", re.I)
_VISIT_DURATION = re.compile(
    r"^\s*(?:visit duration|suggested (?:visit )?duration|time to allow|(?:目安)?所要時間|見学時間の目安|"
    r"소요\s*시간|권장\s*관람\s*시간|관람\s*소요\s*시간|建議停留(?:時間)?|參觀所需時間)(?=\s|[：:|]|$)", re.I)
_HUNIT = r"(?:小時|時間|시간|hours?\b|hrs?\b|h\b)"
_MUNIT = r"(?:分鐘|分|분|minutes?\b|mins?\b|m\b)"
_DURATION_ITEM = re.compile(rf"(\d{{1,3}})\s*({_HUNIT}|{_MUNIT})(?:\s*(\d{{1,2}})\s*{_MUNIT})?", re.I)
_DURATION_RANGE = re.compile(rf"(?:(?:about|approx\.?|約|약)\s*)?(\d{{1,3}})\s*[~〜–-]\s*(\d{{1,3}})\s*({_HUNIT}|{_MUNIT})", re.I)
_SPECIAL_HOURS_TITLE = re.compile(
    r"夜間特別拝観|特別(?:開館|開園|公開|営業)|期間限定|야간 특별|특별 (?:개관|개장|운영)|"
    r"기간 한정|limited.time (?:opening|hours)|special (?:opening|event hours)", re.I)


def _extract(page, country=None, role=None):
    claims = _from_json_ld(page.json_ld)
    seen = {c.field for c in claims}
    lines = [normalize(line) for line in page.lines]
    for claim in _from_lines(lines, country):
        if claim.field not in seen or claim.field in ("menu",):
            claims.append(claim)
            seen.add(claim.field)
    if role in ("SIGHT", "ACTIVITY", "SHOPPING", "MARKET") and (duration := _visit_duration(lines)):
        claims.append(duration)
    if role == "LODGING" and (check_in := _check_in(lines)):
        claims.append(check_in)
    description = page.meta.get("og:description") or page.meta.get("description")
    if description and len(description) >= 20 and "description" not in seen:
        claims.append(Claim("description", {"text": normalize(description)[:600], "lang": page.lang[:5]},
                            "meta", "og:description"))
    if any(_SPECIAL_HOURS_TITLE.search(title) for title in [page.title, *page.headings[:2]]):
        for claim in claims:
            if claim.field in ("opening_hours", "closed_days", "last_entry", "check_in"):
                claim.value.update(seasonal=True, partial=True)
    return claims


# --- JSON-LD ---------------------------------------------------------------------------------

_LD_PLACE_TYPES = re.compile(r"LocalBusiness|Restaurant|Cafe|Bakery|BarOrPub|FoodEstablishment|TouristAttraction|"
                             r"Museum|Park|Place|LandmarksOrHistoricalBuildings|Hotel|LodgingBusiness|Store|"
                             r"Zoo|Aquarium|AmusementPark|PlaceOfWorship|Temple|Shrine|CivicStructure|"
                             r"EntertainmentBusiness|TouristDestination|ArtGallery", re.I)


def _from_json_ld(items):
    claims = []
    for item in items:
        types = item.get("@type")
        types = " ".join(types) if isinstance(types, list) else str(types or "")
        if not _LD_PLACE_TYPES.search(types):
            continue
        hours = _ld_hours(item)
        if hours:
            claims.append(Claim("opening_hours", {"days": hours, "seasonal": False}, "json_ld", "openingHours"))
        if isinstance(item.get("telephone"), str) and re.search(r"\d{6,}", re.sub(r"\D", "", item["telephone"])):
            claims.append(Claim("phone", {"number": item["telephone"].strip()}, "json_ld", "telephone"))
        if isinstance(item.get("priceRange"), str) and item["priceRange"].strip():
            claims.append(Claim("price_range", _price_range_value(item["priceRange"]), "json_ld", "priceRange"))
        reserve = item.get("acceptsReservations")
        if isinstance(reserve, str) and reserve.lower() in ("true", "false"):
            reserve = reserve.lower() == "true"
        if reserve is True and _RESERVATION_REQUIRED.search(str(item.get("description", ""))):
            claims.append(Claim("reservation", {"required": True}, "json_ld", "acceptsReservations"))
        description = item.get("description")
        if isinstance(description, str) and len(description) >= 20:
            claims.append(Claim("description", {"text": normalize(description)[:600], "lang": ""}, "json_ld",
                                "description"))
        if claims:
            break
    return claims


def _ld_hours(item):
    days = {}
    specs = item.get("openingHoursSpecification")
    for spec in specs if isinstance(specs, list) else [specs] if isinstance(specs, dict) else []:
        if not isinstance(spec, dict) or spec.get("validFrom") or spec.get("validThrough"):
            continue
        opens, closes = _hhmm(spec.get("opens")), _hhmm(spec.get("closes"))
        names = spec.get("dayOfWeek")
        for name in names if isinstance(names, list) else [names]:
            day = _day_index(str(name or "").rsplit("/", 1)[-1])
            if day is None:
                continue
            if opens is None or closes is None:
                continue
            if opens == closes == 0:
                days.setdefault(DAYS[day], [])
                continue
            end = closes if closes > opens else closes + DAY_MINUTES
            days.setdefault(DAYS[day], []).append([opens, end])
    raw = item.get("openingHours")
    for text in raw if isinstance(raw, list) else [raw] if isinstance(raw, str) else []:
        for day, window in _osm_style(text):
            days.setdefault(DAYS[day], []).append(window)
    return {d: sorted(v) for d, v in days.items()} if days else None


def _osm_style(text):
    """"Mo-Fr 09:00-17:00" 꼴. 요일이 없으면 매일."""
    out = []
    for part in re.split(r"[;,]", text):
        m = re.match(r"\s*([A-Za-z]{2})(?:\s*-\s*([A-Za-z]{2}))?\s+(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})", part)
        if m:
            a, b = _day_index(m.group(1)), _day_index(m.group(2) or m.group(1))
            if a is None or b is None:
                continue
            start, end = int(m.group(3)) * 60 + int(m.group(4)), int(m.group(5)) * 60 + int(m.group(6))
            for day in _span(a, b):
                out.append((day, [start, end if end > start else end + DAY_MINUTES]))
            continue
        m = re.match(r"\s*(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})\s*$", part)
        if m:
            start, end = int(m.group(1)) * 60 + int(m.group(2)), int(m.group(3)) * 60 + int(m.group(4))
            out += [(d, [start, end if end > start else end + DAY_MINUTES]) for d in range(7)]
    return out


# 기간·공휴일·해 뜨고 지는 시각이 붙은 규칙. 요일 규칙과 섞여 있으면 어느 날 맞는지 몰라 쓰지 않는다.
_OSM_CONDITIONAL = re.compile(r"\b(PH|SH|Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec|week|sunrise|sunset|dawn|dusk)\b"
                              r"|\d{4}|\[|\"|\|\|", re.I)
_OSM_RULE = re.compile(r"^\s*(?:(?P<days>[A-Za-z]{2}(?:\s*-\s*[A-Za-z]{2})?(?:\s*,\s*[A-Za-z]{2}(?:\s*-\s*[A-Za-z]{2})?)*)\s+)?"
                       r"(?P<rest>off|closed|\d{1,2}:\d{2}\s*-\s*\d{1,2}:\d{2}(?:\s*,\s*\d{1,2}:\d{2}\s*-\s*\d{1,2}:\d{2})*)\s*$",
                       re.I)


def osm_hours(text):
    """OSM opening_hours 태그 → opening_hours 값. 기간·공휴일 조건이 붙거나 읽지 못한 규칙이 하나라도 있으면 None이다."""
    text = (text or "").strip()
    if not text:
        return None
    if text == "24/7":
        return {"days": {d: [[0, DAY_MINUTES]] for d in DAYS}, "seasonal": False}
    # 공휴일만 정하는 규칙은 요일 규칙과 따로 놀아 빼고 읽는다. 일정은 공휴일을 따로 판정한다.
    # 규칙은 ;로 나누고, 시각 뒤 쉼표 다음에 요일이 오면("…21:00, Sa-Su …") 그것도 새 규칙이다.
    rules = [r for r in re.split(r";|(?<=\d),\s*(?=[A-Za-z]{2}\b)", text)
             if r.strip() and not re.match(r"\s*(PH|SH)\b", r)]
    if not rules or any(_OSM_CONDITIONAL.search(r) for r in rules):
        return None
    days = {}
    for rule in rules:
        m = _OSM_RULE.match(rule)
        if not m:
            return None
        targets = []
        for group in (m.group("days") or "Mo-Su").split(","):
            ends = [x.strip() for x in group.split("-")]
            a, b = _day_index(ends[0]), _day_index(ends[-1])
            if a is None or b is None:
                return None
            targets += _span(a, b)
        rest = m.group("rest").lower()
        windows = []
        if rest not in ("off", "closed"):
            for start, end in re.findall(r"(\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2})", rest):
                a, b = _hhmm(start), _hhmm(end)
                windows.append([a, b if b > a else b + DAY_MINUTES])
        # 뒤 규칙이 앞 규칙의 같은 요일을 덮는다(OSM 규칙 순서).
        for d in targets:
            days[DAYS[d]] = list(windows)
    return {"days": {d: sorted(v) for d, v in days.items()}, "seasonal": False} if days else None


def _hhmm(value):
    m = re.match(r"\s*(\d{1,2}):(\d{2})", str(value or ""))
    return int(m.group(1)) * 60 + int(m.group(2)) if m else None


def _day_index(name):
    if not name:
        return None
    key = name.strip().lower().rstrip(".")
    if key in _DAY_NAMES:
        return _DAY_NAMES[key]
    return _DAY_NAMES.get(key[:3]) if len(key) >= 3 else _DAY_NAMES.get(key[:1])


def _span(a, b):
    return list(range(a, b + 1)) if a <= b else list(range(a, 7)) + list(range(0, b + 1))


# --- 라벨 줄 ------------------------------------------------------------------------------

def _labeled(lines, label, window=2, min_rest=2):
    """라벨이 있는 줄과 값. 라벨 뒤에 min_rest 글자보다 짧게 남으면(라벨만 있는 줄) 다음 줄을 값으로 붙인다."""
    for i, line in enumerate(lines):
        m = label.search(line)
        if not m:
            continue
        rest = line[m.end():].lstrip(" :：|】」)）]")
        if len(rest) >= min_rest or i + 1 >= len(lines):
            yield line, rest
        else:
            yield " ".join(lines[i:i + 1 + window]), " ".join(lines[i + 1:i + 1 + window])


def _from_lines(lines, country):
    claims = []
    hours = _hours(lines)
    if hours:
        claims.append(hours)
    closed = _closed(lines) or _closed_inline(lines)
    if closed:
        claims.append(closed)
    for c in (_last_entry(lines), _fee(lines, country), _reservation(lines), _parking(lines), _phone(lines),
              _price_range(lines, country), _menu(lines, country)):
        if c:
            claims.append(c)
    return claims


# 약관·개인정보 안내의 "이용시간"과 임시 변경 공지의 시간은 장소 영업시간이 아니다.
_NOT_HOURS_CONTEXT = re.compile(r"서비스\s*이용|개인정보|약관|회원|利用規約|個人情報|年末年始|臨時|変更|お知らせ|임시|변경|공지|명절|연휴|"
                                r"설날|추석|お盆|特別営業|특별\s*영업", re.I)
# 라벨 뒤 값이 이어지는 줄에서 다른 사실 라벨이 나오면 영업시간 덩어리가 끝난다.
_BLOCK_STOP = re.compile(r"料金|入館料|入場料|住所|所在地|アクセス|電話|TEL|駐車|予算|요금|입장료|주소|위치|전화|주차|오시는|가격|"
                         r"admission|address|access|parking|tel", re.I)
HOURS_BLOCK_LINES = 8
# "동궁식물원 : 09:30-19:00"처럼 요일이 아닌 이름 뒤에 시각이 오면 안의 시설 시간이다.
_NAMED_ITEM = re.compile(r"^\s*(?![月火水木金土日平毎월화수목금토일평매주])[^\d:：|]{2,20}\s*[:：|]\s*[^\d]{0,6}\d{1,2}\s*[:：時시]")
_DAY_ROW = re.compile(r"^\s*(?:[月火水木金土日]曜日?|[월화수목금토일]요일|(?:mon|tue|wed|thu|fri|sat|sun)[a-z]*\.?)\s*[|:：]", re.I)


def _hours(lines):
    for evidence, value in _hours_blocks(lines):
        if _subfacility_label(evidence) or _NOT_HOURS_CONTEXT.search(_label_cell(evidence)):
            continue
        if re.search(r"24\s*時間|24\s*시간|24\s*hours", value, re.I) and not _RANGE.search(value):
            return Claim("opening_hours", {"days": {d: [[0, DAY_MINUTES]] for d in DAYS}, "seasonal": False},
                         "text_rule", evidence[:MAX_EVIDENCE])
        days = hours.parse(re.split(r"(?:※|注\s*[:：])", value)[0])
        if days and any(days.values()):
            seasonal = bool(_SEASONAL.search(_SEASON_FREE_LABEL.sub("", evidence)))
            value_ = {"days": days, "seasonal": seasonal}
            # "11〜12月の営業時間 9:10〜16:30"처럼 달 범위가 시각 앞에서 한 기간만 정하면 다른 달에는 맞지 않아 반영하지 않는다.
            # "10時~17時(11月は16時まで)"처럼 뒤에 붙은 예외는 기본 시간이 바깥 창이라 그대로 쓴다.
            first = _RANGE.search(evidence)
            if seasonal and len(_RANGE.findall(value)) == 1 and first and _MONTH_SCOPE.search(evidence[:first.start()]):
                value_["partial"] = True
            return Claim("opening_hours", value_, "text_rule", evidence[:MAX_EVIDENCE])
    return None


def _hours_blocks(lines):
    """(근거, 값) 후보. 라벨 줄에 시각이 없으면 다음 줄들을 다른 사실 라벨 전까지 붙이고, 라벨 없는 요일 표(요일 | 시각 3줄 이상)도 본다."""
    for i, line in enumerate(lines):
        m = HOURS_LABEL.search(line)
        if not m:
            continue
        rest = line[m.end():].lstrip(" :：|】」)）]")
        # 같은 줄의 다음 시간 라벨("[사무실 운영시간]")부터는 다른 시설 시간이다.
        following = HOURS_LABEL.search(rest)
        if following and _RANGE.search(rest[:following.start()]):
            rest = rest[:_label_start(rest, following.start())]
        block = [rest] if rest else []
        if not _RANGE.search(rest):
            for nxt in lines[i + 1:i + 1 + HOURS_BLOCK_LINES]:
                if HOURS_LABEL.search(nxt) or CLOSED_LABEL.match(nxt) or _BLOCK_STOP.match(nxt) or _NAMED_ITEM.match(nxt):
                    break
                block.append(nxt)
        value = " / ".join(block)
        yield (line if len(block) <= 1 else line + " / " + value), value
    for i in range(len(lines) - 2):
        rows = []
        for nxt in lines[i:i + 8]:
            if not _DAY_ROW.match(nxt):
                break
            rows.append(nxt)
        if len(rows) >= 3 and (i == 0 or not _DAY_ROW.match(lines[i - 1])):
            yield " / ".join(rows), " / ".join(rows)


def _label_cell(evidence):
    """라벨이 든 칸(표의 | 사이, 덩어리의 / 사이)에서 첫 시각 앞까지. 옆 칸의 공지·약관 글은 이 영업시간과 상관없다."""
    m = HOURS_LABEL.search(evidence)
    if not m:
        return evidence[:80]
    start = max(evidence.rfind("|", 0, m.start()), evidence.rfind(" / ", 0, m.start()), evidence.rfind("】", 0, m.start()))
    first = _RANGE.search(evidence, m.end())
    return evidence[start + 1:first.start() if first else m.end() + 40]


def _label_start(text, label_at):
    """라벨 앞에 붙은 시설 이름까지 포함한 시작 위치."""
    i = label_at
    while i > 0 and text[i - 1] not in " /|,、[(【":
        i -= 1
    while i > 0 and text[i - 1] in "[(【 ":
        i -= 1
    return i


def _subfacility_label(evidence):
    """시간 라벨 바로 앞(같은 줄)에 부속 시설 이름이 있는지."""
    m = HOURS_LABEL.search(evidence)
    return bool(m) and bool(_SUBFACILITY.search(evidence[max(0, m.start() - 16):m.start()]))


def _day_key(token):
    token = token.strip().lower()
    if re.match(r"[a-z]", token):
        return token[:3]
    return token[:1]


def _closed(lines):
    for evidence, value in _labeled(lines, CLOSED_LABEL):
        head = value[:80]
        if _NO_CLOSED.match(head.strip()) or re.match(r"\s*(?:年中無休|無休|연중\s*무휴|없음|なし)", head):
            return Claim("closed_days", {"days": [], "none": True, "irregular": False}, "text_rule",
                         evidence[:MAX_EVIDENCE])
        # "土曜日 12〜22時"처럼 요일 뒤에 시각이 오면 휴무가 아니라 요일별 영업 안내다.
        if _RANGE.search(head) or re.search(r"\d{1,2}\s*(?:時|시)", head):
            continue
        days = _weekly_days(head)
        irregular = bool(_IRREGULAR.search(head)) or bool(_YEAR_END.search(head))
        if days or irregular:
            return Claim("closed_days", {"days": [DAYS[d] for d in days], "none": False, "irregular": irregular,
                                         "seasonal": bool(_SEASONAL.search(_YEAR_END.sub("", head)))},
                         "text_rule", evidence[:MAX_EVIDENCE])
    return None


_DAY_CLOSED = re.compile(rf"(?:毎週|매주)\s*({_JA_DAY}|{_KO_DAY})\s*(?:は|은|는)?\s*(?:정기\s*)?(?:休館|休園|定休|休業|休み|휴무|휴관|휴장)|"
                         rf"(?<![第\d])({_JA_DAY_STRICT})\s*(?:休館|休園|定休日?|休業)|"
                         rf"\bclosed\s+(?:on\s+)?(?:every\s+)?({_EN_DAY})", re.I)
# 연말연시·명절 휴무는 매주 휴무의 계절 예외가 아니다.
_YEAR_END = re.compile(r"(?:年末年始|お盆|연말연시|설날|추석|명절)\s*(?:[（(][^)）]*[)）])?")


def _closed_inline(lines):
    """"月曜休館"·"매주 월요일 휴관"처럼 라벨 없이 시간 줄에 붙은 휴무."""
    for line in lines:
        if len(line) > 160 or _IRREGULAR.search(line):
            continue
        days = []
        for m in _DAY_CLOSED.finditer(line):
            d = _day_index(_day_key(m.group(1) or m.group(2) or m.group(3)))
            if d is not None and d not in days:
                days.append(d)
        if days:
            return Claim("closed_days", {"days": [DAYS[d] for d in days], "none": False, "irregular": False},
                         "text_rule", line[:MAX_EVIDENCE])
    return None


def _weekly_days(text):
    """조건·순번(第2, 격주)이 붙지 않은 요일만. "月曜日(祝日の場合は翌日)"의 월요일은 매주 휴무로 본다."""
    out = []
    for part in re.split(r"[、,/・·및과와]|\s+", re.sub(r"[（(][^)）]*[)）]", "", text)):
        if not part or _IRREGULAR.search(part) or _SEASONAL.search(part):
            continue
        m = re.fullmatch(rf"(?:毎週|매주)?\s*({_JA_DAY}|{_KO_DAY}|{_EN_DAY}s?)\s*(?:定休日?|休館日?|休み|휴무|휴관|closed)?", part,
                         re.I)
        if m:
            d = _day_index(_day_key(m.group(1)))
            if d is not None and d not in out:
                out.append(d)
    return out


def _visit_duration(lines):
    for evidence, value in _labeled(lines, _VISIT_DURATION, window=1):
        text = value.strip("・ .。")
        if ranged := _DURATION_RANGE.fullmatch(text):
            lo, hi = map(int, ranged.groups()[:2])
            multiplier = 60 if re.fullmatch(_HUNIT, ranged[3], re.I) else 1
            bounds = (lo * multiplier, hi * multiplier)
        else:
            text = re.sub(r"^(?:about|approx\.?|約|약)\s*", "", text, flags=re.I)
            item = _DURATION_ITEM.fullmatch(text)
            if not item or (item[3] and not re.fullmatch(_HUNIT, item[2], re.I)):
                continue
            minutes = int(item[1]) * (60 if re.fullmatch(_HUNIT, item[2], re.I) else 1) + int(item[3] or 0)
            bounds = (minutes, minutes)
        if 1 <= bounds[0] <= bounds[1] <= DAY_MINUTES:
            return Claim("visit_duration", {"min_minutes": bounds[0], "max_minutes": bounds[1]},
                         "text_rule", evidence[:MAX_EVIDENCE])
    return None


def _check_in(lines):
    for evidence, value in _labeled(lines, _CHECK_IN, window=1):
        if re.fullmatch(r"24\s*(?:h|hours?|時間|小时|小時|시간)", value, re.I):
            return Claim("check_in", {"all_day": True}, "text_rule", evidence[:MAX_EVIDENCE])
        if re.search(r"check[ -]?out|front desk|チェックアウト|フロント|체크아웃|프런트|退房|櫃檯", value, re.I):
            continue
        ranges = list(hours.RANGE.finditer(value))
        clocks = list(hours.SINGLE_CLOCK.finditer(value))
        if not clocks or len(clocks) > 2 or (len(clocks) == 2 and len(ranges) != 1):
            continue
        starts = hours.clock_minutes(clocks[0])
        ends = hours.clock_minutes(clocks[-1])
        # 24시간 프런트나 마감만 적힌 문구로 체크인 시작 시각을 추정하지 않는다.
        if starts is None or re.search(r"(?:until\b|no later than|latest|before|まで|受付終了|까지|마감|이전|最晚|截止)", value, re.I) and len(clocks) == 1:
            continue
        scoped = bool(re.search(r"\d+\s*(?:月|월)|วัน|except|週末|주말|平日|평일|レイト|晚到|after.hours|contact|連絡|연락", value, re.I))
        result = {"opens": starts}
        if ranges and ends is not None and ends > starts:
            result["latest_arrival"] = ends
        elif ranges:
            continue
        if scoped:
            result.update(partial=True)
        return Claim("check_in", result, "text_rule", evidence[:MAX_EVIDENCE])
    return None


def _last_entry(lines):
    for evidence, value in _labeled(lines, LAST_ENTRY_LABEL, window=1):
        m = _BEFORE_CLOSE.search(value) or _BEFORE_CLOSE.search(evidence)
        if m:
            minutes = int(next(g for g in m.groups() if g))
            if 0 < minutes <= 180:
                return Claim("last_entry", {"before_close": minutes}, "text_rule", evidence[:MAX_EVIDENCE])
        t = hours.SINGLE_CLOCK.search(value)
        if t and not hours.RANGE.search(value[:t.end() + 6]):
            minute = hours.clock_minutes(t)
            if minute is not None and 6 * 60 <= minute <= 27 * 60:
                return Claim("last_entry", {"minute": minute}, "text_rule", evidence[:MAX_EVIDENCE])
    return None


def _fee(lines, country):
    currency = currency_of(country)
    if currency is None:
        return None
    rule = CURRENCIES[currency]
    for evidence, value in _labeled(lines, FEE_LABEL, window=3):
        head = value[:160]
        if _NOT_ADMISSION.search(evidence[:30]):
            continue
        adult = _ADULT.search(head)
        if adult:
            m = rule.money.search(head, adult.end())
            if m and not _NOT_ADMISSION.search(head[adult.start():m.start()]):
                amount = int(next(g for g in m.groups() if g).replace(",", ""))
                if 0 < amount <= rule.max_admission:
                    return Claim("admission_fee", {"amount": amount, "currency": currency, "free": False,
                                                   "label": adult.group(0)}, "text_rule", evidence[:MAX_EVIDENCE])
        if _FREE.match(head.strip()) or re.match(r"\s*(?:無料|무료)\s*$", head):
            return Claim("admission_fee", {"amount": 0, "currency": currency, "free": True, "label": ""},
                         "text_rule", evidence[:MAX_EVIDENCE])
    return None


def listing_fee(text, country):
    """요금만 적는 칸(위키보야주 price=)의 입장료. 무료이거나, 성인 금액이거나, 금액이 하나뿐일 때만 값을 낸다."""
    currency = currency_of(country)
    if currency is None or not text:
        return None
    text = normalize(text)
    rule = CURRENCIES[currency]
    if _FREE.match(text.strip()):
        return {"amount": 0, "currency": currency, "free": True, "label": ""}
    # "¥500-1000"처럼 범위면 입장료 하나로 정할 수 없다.
    if re.search(r"\d\s*[-~〜–]\s*[¥￥₩]?\s*\d", text):
        return None
    amounts = [int(next(g for g in m.groups() if g).replace(",", "")) for m in rule.money.finditer(text)]
    adult = _ADULT.search(text)
    if adult:
        after = [int(next(g for g in m.groups() if g).replace(",", "")) for m in rule.money.finditer(text, adult.end())]
        amounts = after[:1] or amounts
    elif len(set(amounts)) != 1:
        return None
    if amounts and 0 < amounts[0] <= rule.max_admission:
        return {"amount": amounts[0], "currency": currency, "free": False, "label": adult.group(0) if adult else ""}
    return None


def _reservation(lines):
    for line in lines:
        if len(line) > 120:
            continue
        if _RESERVATION_NOT_NEEDED.search(line):
            return Claim("reservation", {"required": False}, "text_rule", line[:MAX_EVIDENCE])
        if _RESERVATION_REQUIRED.search(line):
            return Claim("reservation", {"required": True}, "text_rule", line[:MAX_EVIDENCE])
    return None


def _parking(lines):
    for evidence, value in _labeled(lines, _PARKING, window=1, min_rest=1):
        head = value[:40]
        if not head or len(evidence) > 120:
            continue
        if _PARKING_NO.match(head.strip()):
            return Claim("parking", {"available": False}, "text_rule", evidence[:MAX_EVIDENCE])
        if _PARKING_YES.search(head):
            return Claim("parking", {"available": True}, "text_rule", evidence[:MAX_EVIDENCE])
    return None


def _phone(lines):
    for line in lines:
        m = _PHONE.search(line)
        if m:
            number = re.sub(r"[‐ー−]", "-", m.group(1)).strip()
            if 9 <= len(re.sub(r"\D", "", number)) <= 13:
                return Claim("phone", {"number": number}, "text_rule", line[:MAX_EVIDENCE])
    return None


def _price_range(lines, country):
    currency = currency_of(country)
    if currency is None:
        return None
    for line in lines:
        m = _PRICE_RANGE.search(line)
        if m:
            low, high = int(m.group(1).replace(",", "")), int(m.group(2).replace(",", ""))
            if 0 < low <= high:
                return Claim("price_range", {"min": low, "max": high, "currency": currency}, "text_rule",
                             line[:MAX_EVIDENCE])
    return None


def _price_range_value(text):
    nums = [int(n.replace(",", "")) for n in re.findall(r"\d[\d,]{2,6}", text)]
    currency = next((code for code, rule in CURRENCIES.items() if rule.symbols.search(text)), None)
    if len(nums) >= 2 and currency:
        return {"min": min(nums), "max": max(nums), "currency": currency}
    return {"text": text.strip()[:40]}


def _menu(lines, country):
    """한 줄에 "이름 가격"이 있거나, 이름 줄 바로 다음 줄이 가격뿐인 메뉴(안내 사이트 메뉴 표). 세 줄 이상일 때만 메뉴로 본다."""
    currency = currency_of(country)
    if currency is None:
        return None
    floor = CURRENCIES[currency].menu_floor
    items = []
    for i, line in enumerate(lines):
        if len(items) >= MAX_MENU_ITEMS:
            break
        name, price = None, None
        m = _MENU_LINE.match(line) if len(line) <= 40 else None
        if m:
            name, price = m.group("name"), m.group("price")
        else:
            only = _PRICE_ONLY.match(line)
            if only and i > 0 and 2 <= len(lines[i - 1]) <= 60 and not _PRICE_ONLY.match(lines[i - 1]):
                name, price = lines[i - 1], only.group(1)
        if name is None or _NOT_ADMISSION.search(name) or FEE_LABEL.search(name) or HOURS_LABEL.search(name):
            continue
        name = name.strip(" ・-…|")
        amount = int(price.replace(",", ""))
        if (len(name) >= 2 and floor <= amount <= floor * 300 and not _DAY_ANY.fullmatch(name) and not re.search(r"\d{3,}", name)
                and re.search(r"[^\W\d_]", name) and not re.search(r"[★☆]", name)):
            if all(it["name"] != name for it in items):
                items.append({"name": name, "price": amount})
    if len(items) >= 3:
        return Claim("menu", {"items": items, "currency": currency}, "text_rule", f"{len(items)} lines")
    return None
