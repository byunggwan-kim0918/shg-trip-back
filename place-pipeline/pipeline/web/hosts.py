"""주소 → 페이지 종류(OFFICIAL·TOURISM·LISTING·WIKI·SNS). 규칙은 url_hosts.tsv와 web_hosts.tsv 두 표에만 둔다."""
from __future__ import annotations

import csv
import os
import re
import urllib.parse

from ..evidence import load_url_hosts

_WEB_HOSTS_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "web_hosts.tsv")
_KINDS = {"platform": "LISTING", "sns": "SNS", "wiki": "WIKI", "tourism": "TOURISM", "listing": "LISTING",
          "reference": "REFERENCE", "api_only": "API_ONLY"}
# 받지 않는 종류. SNS·위키는 장소 내용이 없거나 따로 읽고, API_ONLY는 이용 조건이 붙은 공식 API로만 정보를 받는 사이트다.
NO_FETCH_KINDS = ("SNS", "WIKI", "API_ONLY")
NO_FETCH_SQL = ", ".join(f"'{k}'" for k in NO_FETCH_KINDS)


def load_web_hosts(path=_WEB_HOSTS_FILE):
    with open(path, encoding="utf-8") as f:
        rows = [(r["pattern"].lower(), r["kind"])
                for r in csv.DictReader((line for line in f if not line.startswith("#")), delimiter="\t")]
    unknown = {k for _, k in rows if k not in _KINDS}
    if unknown:
        raise ValueError(f"모르는 종류: {sorted(unknown)}")
    return rows


class HostKinds:
    def __init__(self, url_hosts=None, web_hosts=None):
        self._suffixes = [(h, _KINDS[k]) for h, k in (url_hosts if url_hosts is not None else load_url_hosts())]
        self._web = web_hosts if web_hosts is not None else load_web_hosts()

    def kind(self, url):
        host = host_of(url)
        if not host:
            return None
        # 참고·API 전용 사이트는 url_hosts.tsv의 플랫폼 분류보다 먼저 본다.
        for pattern, kind in self._web:
            if kind in ("reference", "api_only") and (host == pattern or host.endswith("." + pattern)):
                return _KINDS[kind]
        for suffix, kind in self._suffixes:
            if host == suffix or host.endswith("." + suffix):
                return kind
        for pattern, kind in self._web:
            if pattern.startswith("~"):
                if pattern[1:] in host:
                    return _KINDS[kind]
            elif pattern.startswith("."):
                if host.endswith(pattern):
                    return _KINDS[kind]
            elif host == pattern or host.endswith("." + pattern):
                return _KINDS[kind]
        return "OFFICIAL"


def host_of(url):
    try:
        host = urllib.parse.urlsplit(url).hostname or ""
    except ValueError:
        return ""
    return host.lower().removeprefix("www.")


MAX_URL_BYTES = 2000


def canonical(url):
    """조각(#)·추적 쿼리를 떼고, 호스트를 소문자로. 같은 페이지를 한 번만 받는다."""
    if not url:
        return None
    url = url.strip()
    # 아주 긴 주소(한글 제목을 %-인코딩한 글 주소 등)는 색인 키 상한을 넘어 저장이 실패한다.
    if len(url.encode("utf-8")) > MAX_URL_BYTES:
        return None
    if url.startswith("//"):
        url = "https:" + url
    if not url.lower().startswith(("http://", "https://")):
        url = "http://" + url
    try:
        parts = urllib.parse.urlsplit(url)
        port = parts.port
    except ValueError:
        return None
    # 원천의 잘못된 홈페이지 값("/" 없는 긴 글)은 호스트 이름이 되어 web_pages.host(255자)를 넘고 묶음 저장 전체를 막는다.
    if not parts.hostname or len(parts.hostname) > 253 or any(c.isspace() for c in parts.hostname):
        return None
    query = "&".join(q for q in parts.query.split("&")
                     if q and not q.lower().startswith(("utm_", "fbclid", "gclid", "msockid", "yclid", "srsltid")))
    netloc = parts.hostname.lower() + (f":{port}" if port else "")
    # 네이버 블로그 PC 주소는 본문을 iframe으로만 싣고, 모바일 주소가 같은 글을 본문째 준다.
    if netloc == "blog.naver.com" and re.fullmatch(r"/[\w-]+/\d+", parts.path):
        netloc = "m.blog.naver.com"
    path = parts.path or "/"
    # 식당 정보 사이트의 번역판(/kr/ 등)은 주소·전화를 번역해 싣거나 빼서, 같은 가게의 원문 페이지로 받는다.
    for host, prefix in _TRANSLATED_PREFIX:
        if netloc == host:
            path = prefix.sub("/", path, count=1)
    return urllib.parse.urlunsplit((parts.scheme.lower(), netloc, path, query, ""))


_TRANSLATED_PREFIX = (("tabelog.com", re.compile(r"^/(?:kr|en|cn|tw)/")),)
