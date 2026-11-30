"""
받은 페이지가 그 장소를 다루는지. 이름(원문·한국어·괄호 밖)이 제목·머리말·JSON-LD 이름에 있거나, 본문에 이름과 함께
전화번호·우편번호가 있어야 확정한다. 안내 사이트·관광기관 페이지는 여러 곳을 함께 싣기 쉬워 제목·머리말 이름만 본다.
"""
from __future__ import annotations

import re
from dataclasses import dataclass

from ..names import bare_key, exact_key

CONFIRM_SCORE = 0.6
# 다른 장소가 이 장소를 위치로만 적은 제목("大松水産株式会社 | 近江町市場の鮮魚専門店")은 이 장소 페이지가 아니다.
OTHER_ENTITY_CAP = 0.3
_TITLE_SPLIT = re.compile(r"\s*[|｜\-–—:：/／]\s*")
_COMPANY = re.compile(r"株式会社|有限会社|合同会社|\(株\)|（株）|주식회사|\(주\)|co\.,? ?ltd|inc\.|corporation", re.I)
_LOCATION_AFTER = re.compile(r"^(?:の|にある|内の|内|近く|周辺|에 있는|안의|근처|인근)")
_POSTAL = re.compile(r"〒?\s*(\d{3})-?(\d{4})")
_ROMAJI_UNITS = {"chome", "machi", "street", "japan", "prefecture", "district", "village", "building", "floor"}
_KR_PLACE_WORD = re.compile(r"^(?P<base>[가-힣]{1,10}(?:로|길|동|읍|면|리))(?:\d+(?:번?길)?)?$")
_KR_MUNICIPALITY = re.compile(r"^[가-힣]{1,6}(?:시|군|구)$")
_JP_MUNICIPALITY = re.compile(r"(?:東京都|北海道|(?:京都|大阪)府|[^\s\d]{2,3}県)?\s*(?P<city>[^\s\d道府県]{1,5}?[市区郡])")
# 군 이름 없이 町·村부터 적은 주소(美瑛町丸山2丁目)는 그 町·村이 시·구 자리다.
_JP_TOWN_MUNICIPALITY = re.compile(r"^(?:[^\s\d]{2,3}県)?\s*(?P<city>[^\s\d都道府県市区郡]{1,4}[町村])")
# 札幌·旭川 같은 바둑판 주소(南2条西1丁目)는 町名 대신 条·丁目 번호가 동네 낱말이다.
_JP_GRID = re.compile(r"(?P<town>[東西南北]\d+条(?:[東西南北]\d+)?)")
_JP_TOWN = re.compile(r"(?P<town>[一-龥ぁ-んァ-ヶー]{2,8}?)(?:\d|[一二三四五六七八九十]+丁目|丁目|番地|$)")


@dataclass
class Match:
    score: float
    basis: str

    @property
    def confirmed(self):
        return self.score >= CONFIRM_SCORE


def name_keys(names):
    """비교에 쓸 이름 키. 두 글자 이하 키는 다른 낱말에 너무 쉽게 들어 있어 뺀다."""
    keys = set()
    for name in names:
        if not name:
            continue
        for key in (exact_key(name), bare_key(name)):
            if key and len(key) >= 3:
                keys.add(key)
    return keys


def _token_sets(names):
    """띄어 쓴 이름의 낱말 키(두 글자 이상) 묶음. "インド料理 サプナ"는 제목 "インド料理店サプナ"에 낱말이 모두 있다."""
    out = []
    for name in names:
        tokens = [exact_key(t) for t in re.split(r"\s+", name or "") if t]
        tokens = [t for t in tokens if t and len(t) >= 2]
        if len(tokens) >= 2:
            out.append(tokens)
    return out


def phone_digits(phone):
    digits = re.sub(r"\D", "", phone or "")
    if digits.startswith("81") and len(digits) >= 11:
        digits = "0" + digits[2:]
    if digits.startswith("82") and len(digits) >= 11:
        digits = "0" + digits[2:]
    return digits if len(digits) >= 9 else None


def score(page, names, kind, phone=None, address=None, chain=False, region_hints=()):
    """0~1. kind는 OFFICIAL·TOURISM·LISTING·WIKI, chain이면 브랜드 이름만으로 확정하지 않는다.
    region_hints는 주소에 시·구가 없을 때 좌표로 붙인 시·구 이름이다(위치 근거로만 쓴다)."""
    keys = name_keys(names)
    if not keys:
        return Match(0.0, "no_name")
    # 작은 공식 사이트는 제목 없이 첫 줄에 이름을 적는다. 안내 사이트는 첫 줄이 목록일 수 있어 제목·머리말만 본다.
    top = page.lines[:8] if kind == "OFFICIAL" else page.headings[:2]
    heading = " ".join([page.title] + [str(x.get("name", "")) for x in page.json_ld if isinstance(x, dict)]
                       + top + [page.meta.get("og:title", ""), page.meta.get("og:site_name", "")])
    heading_key = exact_key(heading) or ""
    body_key = exact_key(page.text[:20000]) or ""
    in_heading = any(k in heading_key for k in keys) or any(
        all(t in heading_key for t in tokens) for tokens in _token_sets(names))
    other_entity = _other_entity_title(page.title, names)
    in_body = in_heading or any(k in body_key for k in keys)
    digits = phone_digits(phone)
    phone_hit = bool(digits) and digits in re.sub(r"\D", "", page.text[:30000])
    postal_hit = False
    m = _POSTAL.search(address or "")
    if m:
        postal_hit = (m.group(1) + m.group(2)) in re.sub(r"\D", "", page.text[:30000])
    # 스크립트로 그리는 공공 페이지는 본문이 짧아 제목·머리말에만 지역이 나오기도 한다.
    # 장소 이름에 든 지명(神楽坂ルバイヤート)은 위치 근거가 아니라 이름을 지운 제목에서 본다.
    location_text = _without(heading_key, keys) + _without(body_key, keys)
    address_hit, region_hit = _address_hits(address, location_text)
    region_hit = region_hit or any(k and k in location_text for k in _region_keys(region_hints))
    if in_heading:
        s, basis = 0.7, "name_heading"
    elif in_body and kind == "OFFICIAL":
        s, basis = 0.4, "name_body"
    else:
        s, basis = 0.0, "name_absent"
    if phone_hit:
        s, basis = s + 0.3, basis + "+phone"
    if postal_hit:
        s, basis = s + 0.2, basis + "+postal"
    if address_hit:
        s, basis = s + 0.2, basis + "+address"
    elif region_hit:
        basis += "+region"
    if not in_body:
        s = min(s, 0.5)
    if chain and not in_heading:
        s = min(s, 0.5)
    if other_entity:
        s, basis = min(s, OTHER_ENTITY_CAP), basis + "+other_entity"
    return Match(round(min(s, 1.0), 2), basis)


def address_tokens(address):
    """(동네 낱말, 시·구 낱말). 한국은 도로명·동(중앙로·중앙동), 일본은 시·구 다음 町名(神楽坂)이 동네 낱말이다."""
    address = (address or "").strip()
    local, region = set(), set()
    if re.search(r"[가-힣]", address):
        for word in re.split(r"[\s,()]+", address):
            m = _KR_PLACE_WORD.match(word)
            if m and len(m.group("base")) >= 3:
                local.add(m.group("base"))
            elif _KR_MUNICIPALITY.match(word) and not re.search(r"(?:특별|광역|특별자치)시$", word):
                region.add(word[:-1] if len(word) >= 3 else word)
    elif re.fullmatch(r"[A-Za-z0-9\s,.\-−'/]+", address):
        # 로마자 주소(2-11 Kaminoboricho, Naka Ward)의 지명 낱말. Chome·Ward 같은 단위는 뺀다.
        for word in re.findall(r"[A-Za-z]{5,}", address):
            if word.lower() not in _ROMAJI_UNITS:
                local.add(word)
    else:
        # 政令市는 시 뒤에 구가 붙는다(京都市東山区). 마지막 시·구 다음이 町名이다.
        found = list(_JP_MUNICIPALITY.finditer(address)) or list(_JP_TOWN_MUNICIPALITY.finditer(address))[:1]
        for m in found[:2]:
            region.add(m.group("city"))
        if found:
            rest = address[found[-1].end():].strip()
            town = _JP_TOWN.match(rest) or _JP_GRID.match(rest)
            if town:
                local.add(town.group("town"))
    keys = lambda words: {k for k in (exact_key(w) for w in words) if k and len(k) >= 2}
    return keys(local), keys(region)


def _without(text, keys):
    for key in sorted(keys, key=len, reverse=True):
        text = text.replace(key, " ")
    return text


def _region_keys(hints):
    """시·구 이름 키. 한국 시·군·구는 단위를 뗀 이름(수원)으로도 본다."""
    out = set()
    for h in hints:
        key = exact_key(h)
        if key:
            out.add(key)
            if re.fullmatch(r"[가-힣]{2,}[시군구]", key):
                out.add(key[:-1])
    return out


def _address_hits(address, body_key):
    local, region = address_tokens(address)
    return any(k in body_key for k in local), any(k in body_key for k in region)


def _other_entity_title(title, names):
    """제목 첫 조각이 회사 이름이고 장소 이름은 뒤 조각에 위치 수식어로만 나오면 True."""
    parts = [p for p in _TITLE_SPLIT.split(title or "") if p]
    if len(parts) < 2:
        return False
    keys = name_keys(names)
    first = exact_key(parts[0]) or ""
    if any(k in first for k in keys) or not _COMPANY.search(parts[0]):
        return False
    rest = " ".join(parts[1:])
    for name in names:
        bare = (name or "").strip()
        i = rest.find(bare) if bare else -1
        if i >= 0 and not _LOCATION_AFTER.match(rest[i + len(bare):]):
            return False
    return True
