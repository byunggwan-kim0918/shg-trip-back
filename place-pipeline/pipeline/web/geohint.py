"""
좌표 → 가까운 시·구·町·村·군 이름(현지어). 주소에 시·구가 없는 장소(일본 Overture 행의 "3922-50"·로마자 주소, "경포로 365")도 검색으로 찾은
페이지가 같은 지역인지 볼 수 있게 한다. GeoNames 나라 덤프(JP.txt·KR.txt)의 ADM2·ADM3 중심점과 그 한자·가나·한글 별칭을 쓴다.
중심점 근사라 경계 근처는 이웃 시·구일 수 있어, 위치 근거(시·구 이름)로만 쓰고 동네 근거로는 쓰지 않는다.
"""
from __future__ import annotations

import math
import re
from collections import defaultdict

ADMIN_CODES = ("ADM2", "ADM3")
NEAREST = 2
MAX_KM = 15
MIN_LATIN_CHARS = 5
_CELL_DEG = 0.2
_OTHER_SCRIPT = re.compile(r"^[가-힣]{2,6}$")
_LOCAL_NAME = re.compile(r"^(?:[一-龥ぁ-んァ-ヶー]{1,6}[市区町村]|[가-힣]{1,6}[시군구])$")


class AreaNames:
    def __init__(self, rows):
        """rows: [(lat, lon, 이름)]."""
        self._cells = defaultdict(list)
        for lat, lon, name in rows:
            self._cells[_cell(lat, lon)].append((lat, lon, name))

    @classmethod
    def load(cls, path, prefer_hangul=False):
        """prefer_hangul이면 한글 이름을 고른다(나라 설정 local_script). 한국 행에는 한자 별칭(水原市)도 있다."""
        rows = []
        with open(path, encoding="utf-8") as f:
            for line in f:
                cols = line.rstrip("\n").split("\t")
                if len(cols) < 8 or cols[7] not in ADMIN_CODES:
                    continue
                names = [n for n in cols[3].split(",") if _LOCAL_NAME.match(n)
                         and bool(re.match(r"[가-힣]", n)) == prefer_hangul]
                if names:
                    # 영어·한국어 안내 페이지는 시·구를 로마자(Hiroshima)·한글(히로시마)로 적어 그 이름도 함께 둔다.
                    others = [n for n in cols[3].split(",") if _OTHER_SCRIPT.match(n)]
                    local = max(names, key=len)
                    ascii_name = re.split(r"[\s-]", cols[2])[0]
                    # 로마자 짧은 이름(Naka)은 다른 낱말 안에 흔해 뺀다. 政令市 구(広島市中区)는 시 이름도 둔다.
                    city = re.match(r"^(.+?市).+区$", local)
                    candidates = [local] + ([city.group(1)] if city else []) + (
                        [ascii_name] if len(ascii_name) >= MIN_LATIN_CHARS else []) + others[:2]
                    rows.append((float(cols[4]), float(cols[5]), tuple(dict.fromkeys(candidates))))
        return cls(rows)

    def near(self, lat, lon):
        """가까운 시·구 NEAREST곳의 이름들(현지어 먼저, 로마자·한글 표기 포함, MAX_KM 안)."""
        if lat is None or lon is None:
            return []
        lat, lon = float(lat), float(lon)
        ci, cj = _cell(lat, lon)
        found = []
        for i in (ci - 1, ci, ci + 1):
            for j in (cj - 1, cj, cj + 1):
                for plat, plon, names in self._cells.get((i, j), ()):
                    d = _km(lat, lon, plat, plon)
                    if d <= MAX_KM:
                        found.append((d, names if isinstance(names, tuple) else (names,)))
        return [n for _, names in sorted(found)[:NEAREST] for n in names if len(n) >= 2]


def _cell(lat, lon):
    return int(math.floor(lat / _CELL_DEG)), int(math.floor(lon / _CELL_DEG))


def _km(lat1, lon1, lat2, lon2):
    dlat, dlon = math.radians(lat2 - lat1), math.radians(lon2 - lon1)
    a = math.sin(dlat / 2) ** 2 + math.cos(math.radians(lat1)) * math.cos(math.radians(lat2)) * math.sin(dlon / 2) ** 2
    return 6371 * 2 * math.asin(math.sqrt(a))
