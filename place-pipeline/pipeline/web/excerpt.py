"""
저장할 페이지 발췌와 따라갈 안내 하위 페이지. 발췌는 사실이 적힌 줄을 앞에 두어 파서가 놓친 원문을 다시 모을 수 있게 한다.
"""
from __future__ import annotations

import re
import urllib.parse

from .facts import CLOSED_LABEL, FEE_LABEL, HOURS_LABEL, LAST_ENTRY_LABEL, normalize
from .hosts import host_of

MAX_EXCERPT_CHARS = 5000
CONTEXT_LINES = 2
MAX_SUBPAGES = 4
_FACT_WORDS = re.compile(r"予約|駐車|定休|休館|休業|メニュー|予算|ランチ|ディナー|料金|예약|주차|메뉴|가격|"
                         r"reservation|parking|menu|price", re.I)
# 빠진 사실마다 따라갈 안내 링크 낱말(링크 글·경로). 앞에 둔 사실의 링크부터 받는다.
_FIELD_LINKS = {
    "opening_hours": re.compile(r"アクセス|ご?利用案内|拝観|参拝|営業時間|開館|施設案内|館内案内|ご案内|インフォメーション|店舗(?:情報|案内)|"
                                r"이용\s*안내|관람\s*안내|운영\s*시간|영업\s*시간|오시는\s*길|찾아오시는|매장\s*안내|"
                                r"access|information|hours|visit|guide|about|shop|store|info", re.I),
    "admission_fee": re.compile(r"料金|入館料|入場料|拝観料|観覧料|요금|입장료|관람료|이용료|admission|fee|price|ticket", re.I),
    "menu": re.compile(r"メニュー|お品書き|料理|コース|메뉴|가격표|menu|food|drink", re.I),
    "images": re.compile(r"ギャラリー|写真|フォト|갤러리|사진|포토|gallery|photo", re.I),
}
_SKIP_LINK = re.compile(r"\.(?:jpg|jpeg|png|gif|webp|zip|docx?|xlsx?)$|mailto:|tel:|javascript:|#", re.I)


def excerpt(page):
    lines = [normalize(line) for line in page.lines]
    picked = []
    for i, line in enumerate(lines):
        if any(p.search(line) for p in (HOURS_LABEL, CLOSED_LABEL, FEE_LABEL, LAST_ENTRY_LABEL, _FACT_WORDS)):
            picked.extend(range(max(0, i - 1), min(len(lines), i + 1 + CONTEXT_LINES)))
    order = list(dict.fromkeys(picked)) + list(range(min(len(lines), 40)))
    out, size = [], 0
    seen = set()
    for i in order:
        if i in seen or not lines[i]:
            continue
        seen.add(i)
        if size + len(lines[i]) + 1 > MAX_EXCERPT_CHARS:
            break
        out.append(lines[i])
        size += len(lines[i]) + 1
    head = page.title.strip()
    return (head + "\n" if head else "") + "\n".join(out)


def has_facts_text(page):
    return any(HOURS_LABEL.search(line) or CLOSED_LABEL.search(line) or FEE_LABEL.search(line) for line in page.lines)


def guide_links(page, base_url, missing=("opening_hours",)):
    """같은 사이트 안에서 빠진 사실(missing)을 실었을 이용 안내·요금·메뉴·사진 페이지. 사실 순서대로 모아 MAX_SUBPAGES개까지."""
    host = host_of(base_url)
    out = []
    for field in missing:
        pattern = _FIELD_LINKS.get(field)
        if pattern is None:
            continue
        for link in page.links:
            if _SKIP_LINK.search(link.href) or not (pattern.search(link.text) or pattern.search(link.href)):
                continue
            url = urllib.parse.urljoin(base_url, link.href)
            if host_of(url) != host or url.rstrip("/") == base_url.rstrip("/") or url in out:
                continue
            out.append(url)
            break
    for field in missing:
        pattern = _FIELD_LINKS.get(field)
        for link in page.links if pattern else ():
            if len(out) >= MAX_SUBPAGES:
                return out
            if _SKIP_LINK.search(link.href) or not (pattern.search(link.text) or pattern.search(link.href)):
                continue
            url = urllib.parse.urljoin(base_url, link.href)
            if host_of(url) == host and url.rstrip("/") != base_url.rstrip("/") and url not in out:
                out.append(url)
    return out[:MAX_SUBPAGES]
