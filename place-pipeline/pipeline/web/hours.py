"""
영업시간 글 한 덩어리(라벨 뒤 몇 줄)를 요일별 시간 창으로 읽는다. 요일 표기·시각 범위·휴무 표기·휴게 시간을 위치 순서대로 읽어,
요일 표기 뒤의 시각은 다음 요일 표기 전까지 그 요일에, 요일 표기 전의 시각은 모든 요일에 붙인다.
값 형식은 facts.py opening_hours의 days와 같다(분 단위, 빈 목록은 휴무, 없는 요일은 모름).
"""
from __future__ import annotations

import re
import unicodedata

DAYS = ("mon", "tue", "wed", "thu", "fri", "sat", "sun")
DAY_MINUTES = 24 * 60
MIN_WINDOW_MINUTES = 30
MAX_WINDOWS_PER_DAY = 3

_DASH = "~〜\\-–—―−ー－‐‑"
_SEP = rf"\s*(?:[{_DASH}]|から|より|부터|\bto\b|until|till)\s*"
_PREFIX = r"午前|午後|오전|오후|A\.?M\.?|P\.?M\.?|朝|昼|夕方|夕|夜|深夜|새벽|아침|낮|저녁|밤"
_SUFFIX = r"a\.?m\.?|p\.?m\.?"


def _clock_pattern(p):
    return (f"(?P<{p}pre>{_PREFIX})?\\s*(?P<{p}h>\\d{{1,2}})\\s*"
            f"(?:[:：]\\s*(?P<{p}m>\\d{{2}})|時\\s*(?:(?P<{p}jm>\\d{{1,2}})\\s*分|(?P<{p}jh>半))?"
            f"|시\\s*(?:(?P<{p}km>\\d{{1,2}})\\s*분|(?P<{p}kh>반))?)"
            f"(?:\\s*(?P<{p}suf>{_SUFFIX})(?![a-z]))?")


RANGE = re.compile(r"(?<!\d)(?<!\d[:：])" + _clock_pattern("a_") + r"\s*(?:開店|開館|開園|オープン|오픈|open)?" + _SEP
                    + r"(?:翌\s*|익일\s*|다음\s*날\s*)?" + _clock_pattern("b_") + r"(?![\d:])", re.I)
_OPEN_CLOSE = re.compile(r"(?:open|オープン|開店|開館|開園|오픈)\s*[:：]?\s*" + _clock_pattern("a_") + r".{0,24}?"
                         r"(?:close|クローズ|閉店|閉館|閉園|마감|클로즈)\s*[:：]?\s*" + _clock_pattern("b_"), re.I)
SINGLE_CLOCK = re.compile(r"(?<!\d)(?<!\d[:：])" + _clock_pattern("") + r"(?![\d:])", re.I)
_PM_PREFIX = ("午後", "오후", "PM", "P.M.", "P.M", "PM.", "夕方", "夕", "夜", "저녁", "밤")
_NIGHT_PREFIX = ("深夜", "새벽")

# 앞 글자가 낱말 안이면 요일이 아니다(祝前日·平日·毎月·今日·금액·일반).
_BOUNDARY_BEFORE = r"(?:(?<=^)|(?<=[\s(（\[【「『,、・/|:：;~〜\-–—―−ー－·]))"
# 한자 요일 뒤에 경계가 없으면 낱말 안이다(日本料理·月額).
_JA_ATOM = r"[月火水木金土日](?:曜日|曜)?(?=[\s,、・/|:：)）\]】」~〜\-–—―ー－月火水木金土日祝は休定]|\d|$)"
_KO_ATOM = r"[월화수목금토일](?:요일)?(?![가-힣])"
_EN_ATOM = r"\b(?:mon|tue|wed|thu|fri|sat|sun)(?:day|nesday|sday|urday|s)?s?\.?(?![a-z])"
_GROUP = (r"平日|평일|weekdays?|土日祝日?|土日祝|土日|週末|주말|weekends?|毎日|매일|daily|every\s*day|年中無休|연중\s*무휴|"
          r"주\s*7\s*일|7\s*days|祝前日|祝日|祝祭日|休日|공휴일|holidays?")
_ATOM = rf"(?:{_GROUP}|{_JA_ATOM}|{_KO_ATOM}|{_EN_ATOM})"
# "月火水木金"처럼 한자 요일은 구분자 없이 붙여 쓰기도 한다.
_DAY_SPEC = re.compile(rf"{_BOUNDARY_BEFORE}{_ATOM}(?:(?:\s*(?:[{_DASH}・,、/·&]|및|와|과|and)\s*|(?<=[月火水木金土日])(?=[月火水木金土日]))"
                       rf"{_ATOM})*", re.I)
_OFF = re.compile(r"\s*[:：|)）]?\s*(?:は\s*)?(?:定休日?|休館日?|休園日?|休業日?|お休み|休み|休|휴무|휴관|휴점|휴장|정기\s*휴무|휴일|"
                  r"closed|off)(?![a-z])", re.I)
_OFF_BEFORE = re.compile(r"(?:closed(?:\s+on)?|定休日?|休館日?|休業日?|휴무일?|휴관일?|정기\s*휴무)\s*[:：|]?\s*$", re.I)
_BREAK = re.compile(r"(?:休憩|中休み|準備中|ブレイク\s*タイム|ブレーク\s*タイム|브레이크\s*타임|브레이크|휴게\s*시간|break\s*time|break)"
                    r"\s*[:：|]?\s*$", re.I)
_BREAK_AFTER = re.compile(r"\s*[(（]?\s*(?:休憩|中休み|準備中|ブレイク|ブレーク|브레이크|휴게|break)", re.I)
_DAY_INDEX = {"月": 0, "火": 1, "水": 2, "木": 3, "金": 4, "土": 5, "日": 6,
              "월": 0, "화": 1, "수": 2, "목": 3, "금": 4, "토": 5, "일": 6,
              "mon": 0, "tue": 1, "wed": 2, "thu": 3, "fri": 4, "sat": 5, "sun": 6}
_GROUP_DAYS = [
    (re.compile(r"平日|평일|weekdays?", re.I), [0, 1, 2, 3, 4]),
    (re.compile(r"土日祝日?|土日|週末|주말|weekends?", re.I), [5, 6]),
    (re.compile(r"毎日|매일|daily|every\s*day|年中無休|연중\s*무휴|주\s*7\s*일|7\s*days", re.I), list(range(7))),
    (re.compile(r"祝前日|祝日|祝祭日|休日|공휴일|holidays?", re.I), []),
]
_ATOM_RE = re.compile(_ATOM, re.I)
RANGE_JOIN = re.compile(rf"^\s*[{_DASH}]\s*$")


_ZERO_WIDTH = re.compile("[\u200b\u200c\u200d\u2060\ufeff]")


def normalize(text):
    return re.sub(r"\s+", " ", _ZERO_WIDTH.sub("", unicodedata.normalize("NFKC", text or ""))).strip()


def parse(text):
    """{"mon": [[540, 1020]], ...} 또는 None. 휴무 표기가 붙은 요일은 빈 목록이다."""
    text = normalize(text)
    events = []
    for m in _DAY_SPEC.finditer(text):
        days = _spec_days(m.group(0))
        if days is None:
            continue
        off = _OFF.match(text, m.end()) or _OFF_BEFORE.search(text[max(0, m.start() - 14):m.start()])
        events.append((m.start(), m.end(), "off" if off and days else "days", days))
    taken = []
    for m in list(RANGE.finditer(text)) + list(_OPEN_CLOSE.finditer(text)):
        if any(a <= m.start() < b for a, b in taken):
            continue
        window = _window(m)
        if window is None:
            continue
        taken.append((m.start(), m.end()))
        is_break = _BREAK.search(text[max(0, m.start() - 14):m.start()]) or _BREAK_AFTER.match(text, m.end())
        kind = "break" if is_break else "range"
        events.append((m.start(), m.end(), kind, window))
    # 시각 범위 안에 든 요일처럼 보이는 글자(朝·夜 등)는 요일 표기가 아니다.
    events = [e for e in events if e[2] in ("range", "break") or not any(a <= e[0] < b for a, b in taken)]
    events.sort(key=lambda e: e[0])
    general, by_day, breaks, off_days, current = [], {}, [], set(), None
    for _, _, kind, item in events:
        if kind == "days":
            current = item
        elif kind == "off":
            off_days.update(item)
            current = None
        elif kind == "break":
            breaks.append(item)
        elif current is None:
            general.append(item)
        else:
            for d in current:
                by_day.setdefault(d, []).append(item)
    if not general and not by_day and not off_days:
        return None
    out = {}
    for d in range(7):
        if d in off_days and d not in by_day:
            out[DAYS[d]] = []
            continue
        windows = by_day.get(d) or general
        if windows:
            out[DAYS[d]] = _split_breaks(_merge(windows), breaks)[:MAX_WINDOWS_PER_DAY]
    return out or None


def _spec_days(spec):
    """요일 표기 → 요일 번호 목록. 공휴일만 가리키면 빈 목록, 요일이 아니면 None."""
    parts = re.split(rf"(\s*[{_DASH}]\s*)", spec)
    days, pending_range = [], False
    found = False
    for part in parts:
        if not part:
            continue
        if RANGE_JOIN.match(part):
            pending_range = True
            continue
        atoms = []
        for m in _ATOM_RE.finditer(part):
            group = _group(m.group(0))
            if group is not None:
                atoms.append(group)
                found = True
                continue
            d = _day(m.group(0))
            if d is not None:
                atoms.append([d])
                found = True
        if not atoms:
            continue
        if pending_range and days and len(atoms[0]) == 1:
            start = days[-1]
            end = atoms[0][0]
            span = list(range(start, end + 1)) if start <= end else list(range(start, 7)) + list(range(0, end + 1))
            days.extend(x for x in span if x not in days)
            atoms = atoms[1:]
        pending_range = False
        for a in atoms:
            days.extend(x for x in a if x not in days)
    return days if found else None


def _group(token):
    for pattern, days in _GROUP_DAYS:
        if pattern.fullmatch(token.strip()):
            return list(days)
    return None


def _day(token):
    token = token.strip().lower().rstrip(".")
    if re.match(r"[a-z]", token):
        return _DAY_INDEX.get(token[:3])
    return _DAY_INDEX.get(token[:1])


def _clock(m, p):
    hour = int(m.group(p + "h"))
    minute = m.group(p + "m") or m.group(p + "jm") or m.group(p + "km")
    minute = 30 if (m.group(p + "jh") or m.group(p + "kh")) else int(minute) if minute else 0
    if hour > 30 or minute >= 60:
        return None, None
    marker = (m.group(p + "pre") or "").upper().replace(" ", "")
    suffix = (m.group(p + "suf") or "").lower().replace(".", "")
    pm = marker in _PM_PREFIX or suffix == "pm"
    am = marker in ("午前", "오전", "AM", "A.M.", "A.M", "朝", "아침") or suffix == "am"
    if pm and hour < 12:
        hour += 12
    elif marker in _NIGHT_PREFIX and hour < 6:
        hour += 24
    return hour * 60 + minute, ("pm" if pm else "am" if am else None)


def _window(m):
    start, start_marker = _clock(m, "a_")
    end, end_marker = _clock(m, "b_")
    if start is None or end is None:
        return None
    # "PM 1:00 - 6:00", "午後1時~6時"처럼 뒤 시각에 표기가 없으면 앞 표기를 따른다.
    if start_marker == "pm" and end_marker is None and end < 12 * 60 and end + 12 * 60 > start:
        end += 12 * 60
    if end <= start:
        if end + DAY_MINUTES - start > 20 * 60 and not re.search(r"翌|익일|다음\s*날", m.group()):
            return None
        end += DAY_MINUTES
    if not MIN_WINDOW_MINUTES <= end - start <= DAY_MINUTES:
        return None
    return [start, end]


def _merge(windows):
    out = []
    for w in sorted(windows):
        if out and w[0] <= out[-1][1]:
            out[-1][1] = max(out[-1][1], w[1])
        else:
            out.append(list(w))
    return out


def _split_breaks(windows, breaks):
    """창 안쪽에 든 휴게 시간만 창을 나눈다."""
    for b in breaks:
        next_windows = []
        for w in windows:
            if w[0] < b[0] and b[1] < w[1]:
                next_windows += [[w[0], b[0]], [b[1], w[1]]]
            else:
                next_windows.append(w)
        windows = next_windows
    return windows


def clock_minutes(m):
    """SINGLE_CLOCK 일치 → 분. 읽을 수 없는 시각이면 None."""
    return _clock(m, "")[0]
