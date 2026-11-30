"""
검색·사이트 목록으로 찾은 페이지의 주체가 그 장소인지. 이름이 제목에 있어도 다른 대상이 주체인 페이지가 흔하다.
  OTHER     제목의 주체가 딸린·주변 시설(동래시장공영주차장·○○ 근처 한의원), 장소에서 열린 행사, 이름 없는 다른 업체다
  REGION    주소 표지가 붙은 본문 주소가 장소의 시·구와 다른 곳만 가리킨다(같은 이름 다른 지역 가게)
  TYPE      음식점이 아닌 장소인데 제목 주체가 음식점이다(기념탑 이름을 딴 감자탕집)
  MULTI     여러 장소를 묶은 글이다. 연결은 두되 그 글의 사실을 이 장소의 것으로 쓰지 않는다
  OK        위에 해당하지 않는다
판정 낱말은 subject_words.tsv 한 곳에 둔다. 수집 판정(run.subject_status)과 재검증(revalidate)이 이 모듈만 쓴다.
"""
from __future__ import annotations

import csv
import os
import re
from functools import lru_cache

from ..names import exact_key
from .match import _POSTAL, address_tokens, phone_digits

_WORDS_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "subject_words.tsv")
# 하이픈은 앞뒤에 공백이 있을 때만 조각을 나눈다(K-POP·Hokkaido-jingu는 한 이름이다).
_SEGMENT = re.compile(r"\s*(?:[|｜–—:：/／<>《》»«]|\s-\s|\s·\s)\s*")
_LEAD_TAG = re.compile(r"^\s*[\[【]([^\]】]*)[\]】]\s*")
_COUNTED = re.compile(r"\d+\s*(?:곳|선|군데|選|スポット|ヶ所|か所|カ所)|(?<![A-Za-z])(?:top|best)\s*\d+(?!\d)|베스트\s*\d+", re.I)
_ADDRESS_LINE = re.compile(r"주소|소재지|住所|所在地|〒|address", re.I)
_KR_ADDRESS = re.compile(r"(?:서울|부산|대구|인천|광주|대전|울산|세종|경기|강원|충북|충남|전북|전남|경북|경남|제주|충청|전라|경상)[가-힣]*\s+"
                         r"(?P<city>[가-힣]{1,6}[시군구])\s")
_JP_ADDRESS = re.compile(r"(?:東京都|北海道|(?:京都|大阪)府|[^\s\d内の]{2,3}県)\s*(?P<city>[^\s\d道府県内の]{1,5}?[市区郡町村])")
FOOD_ROLES = ("MEAL", "CAFE", "BAR")
# 음식점·숙소는 이름에 업종을 적지 않아도 그 업종 낱말이 제목에 붙는다.
_ROLE_VENUES = {"MEAL": {"레스토랑", "식당", "카페", "レストラン", "食堂", "カフェ"}, "CAFE": {"카페", "カフェ", "레스토랑", "レストラン"},
                "BAR": {"レストラン", "食堂"}, "LODGING": {"호텔", "모텔", "펜션", "게스트하우스", "리조트", "콘도", "ホテル", "旅館", "の宿",
                                                         "hotel"}}


@lru_cache(maxsize=1)
def words():
    """{종류: 낱말 키들}. 긴 낱말부터 정해진 순서라 같은 제목이면 늘 같은 사유가 남는다(공영주차장이 주차장보다 먼저)."""
    out = {}
    with open(_WORDS_FILE, encoding="utf-8") as f:
        for row in csv.DictReader((line for line in f if not line.startswith("#")), delimiter="\t"):
            out.setdefault(row["kind"], set()).add(exact_key(row["word"]))
    return {kind: tuple(sorted(keys, key=lambda w: (-len(w), w))) for kind, keys in out.items()}


def segments(title):
    """제목 조각들. 앞의 [지역 맛집] 같은 꼬리표는 떼고, 꼬리표만 있으면 꼬리표 하나다."""
    title = (title or "").strip()
    tag = _LEAD_TAG.match(title)
    rest = title[tag.end():] if tag else title
    parts = [p for p in _SEGMENT.split(rest) if p.strip()]
    return parts or ([tag.group(1)] if tag else [])


def subject(title):
    """제목의 주체 조각(첫 조각)."""
    parts = segments(title)
    return parts[0] if parts else ""


def name_keys(names):
    return sorted({k for k in (exact_key(n) for n in names) if len(k) >= 2}, key=len, reverse=True)


def named_in_head(title, names):
    """제목 첫 조각에 있는 장소 이름 키. 없으면 None."""
    head = exact_key(subject(title))
    return next((k for k in name_keys(names) if k in head), None)


def check(page, place, names):
    """(판정, 근거). place는 place_role·address·phone을 담은 dict, names는 장소 이름들(원문·현지어·한국어·영어).
    다른 대상이 주체라는 신호가 있을 때만 거른다. 장소 이름이 제목 뒤 조각(사이트·소개 자리)에만 있는 페이지는 흔하다."""
    title = page.title or ""
    keys = name_keys(names)
    if not keys:
        return "OK", "no_name"
    lexicon = words()
    pieces = [exact_key(p) for p in segments(title)]
    head = pieces[0] if pieces else ""
    own = "".join(keys)
    role = place.get("place_role") or ""
    allowed = {exact_key(w) for w in _ROLE_VENUES.get(role, ())}
    hit = next((k for k in keys if k in head), None)
    if _is_multi(title, hit, lexicon):
        return "MULTI", "multi:title"
    if not _named(exact_key(title), keys, names) and not _strong_identity(page, place):
        # 제목에 이름이 없으면 본문 목록·주변 주소로 걸린 다른 페이지일 수 있어 전화·우편번호가 맞아야 이 장소 페이지다.
        return "OTHER", "name_not_in_title"
    rest = head.replace(hit, " ") if hit else head
    attached = lambda word: any(k + word in piece for k in keys for piece in pieces)  # noqa: E731
    for word in lexicon.get("near", ()):
        if word not in own and attached(word):
            return "OTHER", f"near:{word}"
    for word in lexicon.get("annex", ()):
        if word not in own and (word in rest or attached(word)):
            return "OTHER", f"annex:{word}"
    for word in lexicon.get("venue", ()):
        if word in own or word in allowed or word not in rest:
            continue
        # 이름 바로 뒤의 시설 유형은 같은 장소의 긴 이름이다(리움미술관, 箱根彫刻の森美術館).
        if not (hit and hit + word in head):
            return "OTHER", f"venue:{word}"
    if not any(w in own for w in lexicon.get("event", ())):
        for word in lexicon.get("event", ()):
            # 공연장·행사장·イベント会場은 행사가 아니라 장소 안내다.
            if word in rest and not re.search(re.escape(word) + "(?:장|장소|会場)", rest):
                return "OTHER", f"event:{word}"
    if role not in FOOD_ROLES + ("SHOPPING", "LODGING") and not hit and re.search(r"(?:店|[가-힣]점)$", subject(title).strip()):
        # 제목 주체가 "○○店"·"○○점"인 가게인데 장소는 가게가 아니다(구·시 이름을 단 체인 지점).
        return "OTHER", "store_subject"
    if role not in FOOD_ROLES:
        for word in lexicon.get("food", ()):
            if word in rest and word not in own:
                return "TYPE", f"food:{word}"
    region = _region_conflict(page, place)
    if region:
        return "REGION", region
    return "OK", "subject"


def shared_outliers(title, linked):
    """한 페이지가 서로 다른 지역 장소 여럿에 확정돼 있으면, 제목 첫 조각에 이름이 없는 장소 id.
    linked: [(장소 id, 이름들, 지역)]. 지역이 비어 있는 장소는 지역 수에 넣지 않는다."""
    if len({region for _, _, region in linked if region}) < 2:
        return set()
    return {place_id for place_id, names, _ in linked if not named_in_head(title, names)}


def _is_multi(title, name_head, lexicon):
    """숫자 붙은 묶음("5곳"·"25選")이거나, 제목 첫 조각에 장소 이름이 없는데 묶음 낱말(총정리·まとめ)이 있으면 묶음 글이다."""
    if _COUNTED.search(title or ""):
        return True
    if name_head:
        return False
    whole = exact_key(title)
    return any(w in whole for w in lexicon.get("multi", ()))


def _named(whole, keys, names):
    """제목에 이름이 있다. 띄어 쓴 이름은 낱말이 모두 있으면 된다("부산 송도해상케이블카"와 "부산 서구 송도 해상 케이블카")."""
    if any(k in whole for k in keys):
        return True
    for name in names:
        tokens = [exact_key(t) for t in (name or "").split()]
        tokens = [t for t in tokens if len(t) >= 2]
        if len(tokens) >= 2 and all(t in whole for t in tokens):
            return True
    return False


def _strong_identity(page, place):
    """본문에 장소 전화번호나 우편번호가 있다."""
    text = re.sub(r"\D", "", " ".join(page.lines[:400])[:30000])
    digits = phone_digits(place.get("phone"))
    if digits and digits in text:
        return True
    m = _POSTAL.search(place.get("address") or "")
    return bool(m) and (m.group(1) + m.group(2)) in text


def _region_conflict(page, place):
    """장소의 시·구 이름이 본문에 없고, 주소 표지가 붙은 줄의 시·군·구(일본 시·구·군·町村)가 모두 장소 주소와 다르면 그 이름들.
    운영사 본사 주소 같은 바닥글을 피하려고 표지 없는 줄은 보지 않는다. 단위가 다른 이름(湯布院町와 由布市)은 견주지 않는다."""
    _, region = address_tokens(place.get("address"))
    if not region:
        return None
    body = exact_key(" ".join([page.title or ""] + page.lines[:200])[:20000])
    if any(r in body for r in region):
        return None
    text = " ".join([line for line in page.lines[:200] if _ADDRESS_LINE.search(line)][:10])[:3000]
    if not text:
        return None
    cities = {exact_key(m.group("city")) for m in _KR_ADDRESS.finditer(text + " ")} | \
             {exact_key(m.group("city")) for m in _JP_ADDRESS.finditer(text)}
    comparable = {c for c in cities if c and any(_same_level(c, r) for r in region)}
    if any(_stem(c) == _stem(r) for c in comparable for r in region):
        return None
    return "region:" + ",".join(sorted(comparable))[:60] if comparable else None


def _stem(city):
    """한국 시·군·구는 단위를 뗀 이름으로 견준다(match.address_tokens가 고성군을 고성으로 둔다)."""
    return city[:-1] if re.fullmatch(r"[가-힣]{2,}[시군구]", city) else city


def _same_level(city, region):
    if re.fullmatch(r"[가-힣]+", city) and re.fullmatch(r"[가-힣]+", region):
        return True
    return city[-1] == region[-1]
