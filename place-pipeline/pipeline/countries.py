"""
나라별 설정(countries/<코드>.json). 수집 엔진은 하나이고, 나라마다 다른 값(언어·통화·원천 파일·검색 공급자 순서·검색 낱말·
전문 사이트·호출 한도·주기·배치 단계 환경)은 이 파일에만 둔다. 새 나라는 설정 파일 하나와, 필요하면 어댑터(사이트·통화 규칙)만 더한다.
"""
from __future__ import annotations

import json
import os
import re
from dataclasses import dataclass, field
from datetime import timedelta

COUNTRIES_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "countries")
TASKS = ("sources", "opendata", "releases", "catalog", "sync", "snapshots", "revalidate", "hotpepper", "sites", "crawl", "phones", "apply", "core_review")
_DURATION = re.compile(r"^(\d+)([hd])$")


def duration(text):
    """"12h"·"30d" → timedelta."""
    m = _DURATION.match(str(text or ""))
    if not m:
        raise ValueError(f"기간 형식이 아니다: {text!r} (예: 12h, 30d)")
    n = int(m.group(1))
    return timedelta(hours=n) if m.group(2) == "h" else timedelta(days=n)


@dataclass(frozen=True)
class Country:
    code: str
    enabled: bool
    languages: tuple
    timezone: str
    currency: str
    database: dict
    admin: dict
    sources: dict
    catalog: str | None
    public_apis: dict
    search: dict
    sites: tuple
    limits: dict
    java_stages: dict
    cadence: dict
    refresh: dict
    raw: dict = field(repr=False, default_factory=dict)

    def every(self, task):
        """그 작업의 주기. 설정에 없으면 None(이 나라에서는 돌지 않는다)."""
        value = self.cadence.get(task)
        return duration(value) if value else None

    def path(self, value):
        """설정의 상대 경로는 place-pipeline 기준이다."""
        if not value:
            return None
        return value if os.path.isabs(value) else os.path.join(os.path.dirname(COUNTRIES_DIR), value)


def load(code, directory=COUNTRIES_DIR):
    with open(os.path.join(directory, f"{code.upper()}.json"), encoding="utf-8") as f:
        raw = json.load(f)
    country = Country(
        code=raw["country"], enabled=bool(raw.get("enabled", False)), languages=tuple(raw.get("languages", [])),
        timezone=raw["timezone"], currency=raw["currency"], database=raw.get("database", {}),
        admin=raw.get("admin", {}), sources=raw.get("sources", {}), catalog=raw.get("catalog"),
        public_apis=raw.get("public_apis", {}), search=raw.get("search", {}), sites=tuple(raw.get("sites", [])),
        limits=raw.get("limits", {}), java_stages=raw.get("java_stages", {}),
        cadence=raw.get("cadence", {}), refresh=raw.get("refresh", {}), raw=raw)
    validate(country)
    return country


def validate(country):
    """잘못된 설정은 실행 전에 막는다(모르는 작업·기간 형식·통화 규칙 없는 통화)."""
    if country.code != country.code.upper() or len(country.code) != 2:
        raise ValueError(f"국가 코드는 ISO 두 글자 대문자다: {country.code}")
    unknown = set(country.cadence) - set(TASKS)
    if unknown:
        raise ValueError(f"{country.code}: 모르는 작업 {sorted(unknown)}")
    for value in country.cadence.values():
        duration(value)
    releases = country.raw.get("releases", {})
    from .releases import REFRESHERS
    unknown = set(releases) - set(REFRESHERS)
    if unknown:
        raise ValueError(f"{country.code}: 갱신할 수 없는 원천 {sorted(unknown)}(pipeline/releases.py REFRESHERS)")
    no_path = set(releases) - set(country.sources)
    if no_path:
        raise ValueError(f"{country.code}: releases에 있지만 sources 경로가 없는 원천 {sorted(no_path)}")
    for spec in releases.values():
        duration(spec.get("min_age", "1d"))
    for key in ("complete", "temp_failed", "quota_wait"):
        duration(country.refresh.get(key, "1d"))
    for value in country.refresh.get("needs_more", []):
        duration(value)
    from .web.facts import CURRENCIES
    # 원천 수집 전용 국가는 가격을 추출하지 않고 원래 ISO 통화 코드만 보존한다.
    collection_only = country.raw.get("collection_only") is True and not country.enabled
    if country.currency not in CURRENCIES and not collection_only:
        raise ValueError(f"{country.code}: 금액 규칙이 없는 통화 {country.currency}(pipeline/web/facts.py CURRENCIES)")


def enabled(directory=COUNTRIES_DIR):
    codes = sorted(name[:-5] for name in os.listdir(directory) if re.fullmatch(r"[A-Z]{2}\.json", name))
    return [c for c in (load(code, directory) for code in codes) if c.enabled]


_CACHE = {}


def get(code):
    """수집 코드 안에서 나라 설정을 한 번만 읽는다. 설정 파일이 없는 나라는 None."""
    if not code:
        return None
    if code not in _CACHE:
        try:
            _CACHE[code] = load(code)
        except FileNotFoundError:
            _CACHE[code] = None
    return _CACHE[code]
