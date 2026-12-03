"""
장소 페이지를 일반 HTTP로 받는다. robots.txt를 따르고, 호스트마다 간격을 두고, 사설망 주소는 받지 않는다.
조건부 요청(ETag·Last-Modified)으로 바뀌지 않은 페이지는 본문을 다시 받지 않는다. CAPTCHA·접근 제한은 넘지 않고 실패로 남긴다.
"""
from __future__ import annotations

import hashlib
import http.client
import ipaddress
import re
import socket
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import urllib.robotparser
import zlib
from dataclasses import dataclass, field

from ..wikidata import USER_AGENT

ROBOTS_AGENT = "shg-trip"
REQUEST_TIMEOUT_SECONDS = 20
# 소켓 시간 제한은 읽기 한 번마다라, 조금씩 흘려보내는 서버는 요청 전체에 기한을 둬야 끊긴다.
REQUEST_DEADLINE_SECONDS = 30
READ_CHUNK = 64 * 1024
MAX_BYTES = 3 * 1024 * 1024
# sitemap 한 장은 주소 5만 개(약 10MB)까지다.
SITEMAP_MAX_BYTES = 20 * 1024 * 1024
MAX_REDIRECTS = 5
# 작은 관광지 사이트는 공유 호스팅이라 몰아서 받으면 느려지거나 막힌다.
HOST_INTERVAL_SECONDS = 2.0
ROBOTS_TTL_SECONDS = 24 * 3600
# 403·429를 받은 호스트는 요청 간격을 늘린다. 몰아서 받아 막힌 사이트가 많다.
REFUSAL_BACKOFF_SECONDS = 30.0
MAX_BACKOFF_SECONDS = 600.0
# 요청 안에서 기다릴 수 있는 호스트 간격. 이보다 길면 거부로 늦춘 호스트다.
MAX_INLINE_WAIT_SECONDS = 10.0
HTML_TYPES = ("text/html", "application/xhtml+xml")
PDF_TYPE = "application/pdf"
# 보내지 않고 돌려준 429(그 호스트가 거부해 미루는 중)의 오류 글. 실제 거부와 구별한다.
BACKING_OFF = "호스트가 접근을 거부해 미룸"
_CHARSET = re.compile(rb'<meta[^>]+charset=["\']?([A-Za-z0-9_\-]+)', re.I)


class BlockedHost(Exception):
    """사설망·루프백·링크 로컬 주소, http(s)가 아닌 주소."""


class UnknownHost(Exception):
    """도메인이 풀리지 않는다(만료·폐업 사이트가 많다)."""


@dataclass
class Response:
    url: str
    final_url: str
    status: int
    content_type: str = ""
    body: bytes = b""
    text: str = ""
    etag: str | None = None
    last_modified: str | None = None
    not_modified: bool = False
    content_hash: str | None = None
    error: str | None = None
    outcome: str = "OK"
    elapsed: float = 0.0
    headers: dict = field(default_factory=dict)


DNS_STATS = {"lookups": 0, "seconds": 0.0}
_DNS_LOCK = threading.Lock()


def _getaddrinfo(*args, **kwargs):
    started = time.monotonic()
    try:
        return socket.getaddrinfo(*args, **kwargs)
    finally:
        with _DNS_LOCK:
            DNS_STATS["lookups"] += 1
            DNS_STATS["seconds"] += time.monotonic() - started


def check_public(url):
    """http(s)이고 호스트가 공인 주소로만 풀리는지. 아니면 BlockedHost."""
    parts = urllib.parse.urlsplit(url)
    if parts.scheme not in ("http", "https") or not parts.hostname:
        raise BlockedHost(f"지원하지 않는 주소: {url[:80]}")
    try:
        infos = _getaddrinfo(parts.hostname, parts.port or (443 if parts.scheme == "https" else 80))
    except socket.gaierror as e:
        raise UnknownHost(f"이름 풀이 실패: {parts.hostname}") from e
    for info in infos:
        address = ipaddress.ip_address(info[4][0])
        if not address.is_global:
            raise BlockedHost(f"공인 주소가 아님: {parts.hostname}")


def public_address(host, port):
    """host를 풀어 공인 주소 하나를 돌려준다. 풀린 주소 중 하나라도 공인이 아니면 BlockedHost(섞어 두는 우회를 막는다)."""
    try:
        infos = _getaddrinfo(host, port, type=socket.SOCK_STREAM)
    except socket.gaierror as e:
        raise UnknownHost(f"이름 풀이 실패: {host}") from e
    addresses = [info[4][0] for info in infos]
    if not addresses or any(not ipaddress.ip_address(a).is_global for a in addresses):
        raise BlockedHost(f"공인 주소가 아님: {host}")
    return addresses[0]


class _PinnedHTTPConnection(http.client.HTTPConnection):
    """확인한 공인 IP로 바로 연결한다. 확인 뒤 다시 이름을 풀면 그사이 사설 주소로 바뀔 수 있다(DNS rebinding)."""

    def connect(self):
        self.sock = socket.create_connection((public_address(self.host, self.port), self.port), self.timeout)


class _PinnedHTTPSConnection(http.client.HTTPSConnection):
    def connect(self):
        sock = socket.create_connection((public_address(self.host, self.port), self.port), self.timeout)
        # 인증서는 원래 호스트 이름으로 검증한다.
        self.sock = self._context.wrap_socket(sock, server_hostname=self.host)


class PinnedHTTPHandler(urllib.request.HTTPHandler):
    def http_open(self, req):
        return self.do_open(_PinnedHTTPConnection, req)


class PinnedHTTPSHandler(urllib.request.HTTPSHandler):
    def https_open(self, req):
        return self.do_open(_PinnedHTTPSConnection, req, context=self._context)


def pinned_opener(*handlers):
    """공인 IP 고정 연결 opener. 프록시 설정을 쓰지 않는다(프록시를 거치면 연결 대상을 고정할 수 없다)."""
    return urllib.request.build_opener(urllib.request.ProxyHandler({}), PinnedHTTPHandler(), PinnedHTTPSHandler(),
                                       *handlers)


def decode(body, content_type):
    """헤더 → meta charset → UTF-8 → 일본·한국 레거시 인코딩 순으로 읽는다."""
    candidates = []
    m = re.search(r"charset=([A-Za-z0-9_\-]+)", content_type or "", re.I)
    if m:
        candidates.append(m.group(1))
    m = _CHARSET.search(body[:4096])
    if m:
        candidates.append(m.group(1).decode("ascii", "ignore"))
    candidates += ["utf-8", "cp932", "euc-jp", "cp949"]
    for name in candidates:
        try:
            return body.decode(_alias(name)).replace("\x00", "")
        except (LookupError, UnicodeDecodeError):
            continue
    # NUL은 PostgreSQL text에 넣을 수 없다.
    return body.decode("utf-8", "replace").replace("\x00", "")


def _alias(name):
    name = name.lower()
    return {"shift_jis": "cp932", "shift-jis": "cp932", "sjis": "cp932", "x-sjis": "cp932",
            "euc-kr": "cp949", "ks_c_5601-1987": "cp949"}.get(name, name)


def inflate(raw, encoding, max_bytes):
    """gzip·deflate를 max_bytes까지만 푼다. 넘으면 None(압축 폭탄)."""
    if encoding not in ("gzip", "deflate"):
        return raw
    if encoding == "gzip":
        decoder = zlib.decompressobj(16 + zlib.MAX_WBITS)
    else:
        decoder = zlib.decompressobj()
        try:
            out = decoder.decompress(raw, max_bytes + 1)
        except zlib.error:
            decoder = zlib.decompressobj(-zlib.MAX_WBITS)
            out = decoder.decompress(raw, max_bytes + 1)
        return None if len(out) > max_bytes or decoder.unconsumed_tail else out
    out = decoder.decompress(raw, max_bytes + 1)
    return None if len(out) > max_bytes or decoder.unconsumed_tail else out


def read_limited(response, max_bytes, deadline, truncate=False):
    """(본문, OK·TOO_LARGE·SLOW). 기한(time.monotonic 값)이 지나면 읽기를 멈춘다. truncate면 앞 max_bytes만 읽고 OK."""
    chunks, size = [], 0
    while True:
        if time.monotonic() > deadline:
            return b"".join(chunks), "SLOW"
        chunk = response.read(min(READ_CHUNK, max_bytes - size) if truncate else READ_CHUNK)
        if not chunk:
            return b"".join(chunks), "OK"
        chunks.append(chunk)
        size += len(chunk)
        if truncate and size >= max_bytes:
            return b"".join(chunks), "OK"
        if size > max_bytes:
            return b"".join(chunks), "TOO_LARGE"


def request_url(url):
    """요청 줄에 쓸 수 있는 주소. 페이지가 준 링크의 공백·한글·일본어 경로를 퍼센트 인코딩한다(이미 인코딩된 %xx는 그대로)."""
    parts = urllib.parse.urlsplit(url.strip())
    path = urllib.parse.quote(parts.path, safe="/%:@!$&'()*+,;=-._~")
    query = urllib.parse.quote(parts.query, safe="=&%/?:@!$'()*+,;-._~")
    return urllib.parse.urlunsplit((parts.scheme, parts.netloc, path, query, ""))


class Fetcher:
    """스레드 여럿이 함께 쓴다. 호스트 간격과 robots.txt 캐시를 공유한다."""

    def __init__(self, host_interval=HOST_INTERVAL_SECONDS, opener=None, resolve=check_public):
        self.host_interval = host_interval
        self._opener = opener or pinned_opener(_NoRedirect())
        self._resolve = resolve
        self._lock = threading.Lock()
        self._host_locks = {}
        self._host_next = {}
        self._robots = {}
        self.stats = {"requests": 0, "bytes": 0, "robots_denied": 0, "robots_unavailable": 0, "not_modified": 0,
                      "robots_fetches": 0, "host_wait_seconds": 0.0}
        # 요청 한 번(호스트 간격 대기 제외)의 응답 시간(초). 실행 보고의 p50·p95·p99에 쓴다.
        self.latencies = []

    def allowed(self, url):
        parts = urllib.parse.urlsplit(url)
        origin = f"{parts.scheme}://{parts.netloc}"
        with self._lock:
            cached = self._robots.get(origin)
        if cached and time.monotonic() - cached[0] < ROBOTS_TTL_SECONDS:
            parser = cached[1]
        else:
            parser = urllib.robotparser.RobotFileParser()
            self.stats["robots_fetches"] += 1
            response = self._get(origin + "/robots.txt", {}, max_bytes=512 * 1024)
            # RFC 9309: 4xx는 제한 없음, 5xx·닿지 않음은 전부 금지로 본다. 인증 요구(401·403)도 금지로 둔다.
            # 일시 오류의 금지는 하루 캐시하지 않고 다음 요청에서 다시 묻는다.
            # 본문을 다 받지 못한 200(기한 초과·크기 초과·압축 오류)과 보내지 않은 요청(거부 백오프), 429도 규칙을 모르는 것이라 금지로 본다.
            unavailable = (response.status >= 500 or response.status == 429
                           or response.outcome not in ("OK", "HTTP_ERROR", "TOO_LARGE") or response.error == BACKING_OFF)
            # 상한(512KB)을 넘는 robots.txt는 다시 받아도 같아 금지로 하루 캐시한다.
            if response.status in (401, 403) or unavailable or response.outcome == "TOO_LARGE":
                parser.disallow_all = True
                parser.unavailable = unavailable
            elif response.status >= 400:
                parser.allow_all = True
            else:
                parser.parse(decode(response.body, response.content_type).splitlines())
            if not getattr(parser, "unavailable", False):
                with self._lock:
                    self._robots[origin] = (time.monotonic(), parser)
        return parser.can_fetch(ROBOTS_AGENT, url) and parser.can_fetch(USER_AGENT, url)

    def robots_unavailable(self, url):
        parts = urllib.parse.urlsplit(url)
        with self._lock:
            return f"{parts.scheme}://{parts.netloc}" not in self._robots

    def fetch(self, url, etag=None, last_modified=None):
        """robots.txt가 막으면 outcome ROBOTS, 사설망이면 BLOCKED_HOST. 304면 not_modified."""
        try:
            self._resolve(url)
        except BlockedHost as e:
            return Response(url, url, 0, error=str(e), outcome="BLOCKED_HOST")
        except UnknownHost as e:
            return Response(url, url, 0, error=str(e), outcome="NO_HOST")
        if not self.allowed(url):
            if self.robots_unavailable(url):
                self.stats["robots_unavailable"] += 1
                return Response(url, url, 0, error="robots.txt를 받지 못함", outcome="ROBOTS_ERROR")
            self.stats["robots_denied"] += 1
            return Response(url, url, 0, error="robots.txt", outcome="ROBOTS")
        headers = {}
        if etag:
            headers["If-None-Match"] = etag
        if last_modified:
            headers["If-Modified-Since"] = last_modified
        response = self._get(url, headers)
        if response.not_modified:
            self.stats["not_modified"] += 1
        return response

    def fetch_raw(self, url, max_bytes=SITEMAP_MAX_BYTES):
        """sitemap처럼 HTML이 아닌 공개 문서를 같은 robots·사설망·간격 규칙으로 받는다. 본문은 body(gzip이면 푼 것)."""
        try:
            self._resolve(url)
        except (BlockedHost, UnknownHost) as e:
            return Response(url, url, 0, error=str(e), outcome="BLOCKED_HOST")
        if not self.allowed(url):
            return Response(url, url, 0, error="robots.txt", outcome="ROBOTS")
        response = self._get(url, {}, max_bytes=max_bytes)
        if response.body[:2] == b"\x1f\x8b":
            body = inflate(response.body, "gzip", max_bytes)
            if body is None:
                return Response(url, response.final_url, response.status, error="풀면 너무 크다", outcome="TOO_LARGE")
            response.body = body
        return response

    def _get(self, url, headers, max_bytes=MAX_BYTES):
        current = url
        started = time.monotonic()
        for _ in range(MAX_REDIRECTS + 1):
            try:
                self._resolve(current)
            except BlockedHost as e:
                return Response(url, current, 0, error=str(e), outcome="BLOCKED_HOST")
            except UnknownHost as e:
                return Response(url, current, 0, error=str(e), outcome="NO_HOST")
            # 리다이렉트 대상 사이트의 robots.txt도 따른다(처음 주소만 확인하면 다른 사이트의 금지 경로를 받게 된다).
            if current != url and not url.endswith("/robots.txt") and not self.allowed(current):
                return Response(url, current, 0, error="robots.txt(리다이렉트 대상)", outcome="ROBOTS")
            host = urllib.parse.urlsplit(current).hostname
            if self.next_slot(host) - time.monotonic() > MAX_INLINE_WAIT_SECONDS:
                # 리다이렉트·하위 페이지·사진으로 접근 거부 중인 호스트에 닿으면 기다리지 않고 거부로 돌려준다(작업 스레드를 오래 묶지 않는다).
                return Response(url, current, 429, error=BACKING_OFF, outcome="HTTP_ERROR")
            self._wait_turn(host)
            request = urllib.request.Request(request_url(current), headers={
                "User-Agent": USER_AGENT, "Accept": "text/html,application/xhtml+xml,application/pdf;q=0.8,*/*;q=0.5",
                "Accept-Language": "ja,ko;q=0.9,en;q=0.7", "Accept-Encoding": "gzip, deflate", **headers})
            self.stats["requests"] += 1
            sent = time.monotonic()
            try:
                with self._opener.open(request, timeout=REQUEST_TIMEOUT_SECONDS) as r:
                    return self._read(url, current, r, max_bytes, started, sent)
            except _Redirect as redirect:
                current = urllib.parse.urljoin(current, redirect.location)
                continue
            except urllib.error.HTTPError as e:
                if e.code == 304:
                    return Response(url, current, 304, not_modified=True, outcome="OK",
                                    elapsed=time.monotonic() - started)
                if e.code in (403, 429):
                    self._back_off(urllib.parse.urlsplit(current).hostname, e.headers.get("Retry-After") if e.headers else None)
                return Response(url, current, e.code, error=f"HTTP {e.code}", outcome="HTTP_ERROR",
                                elapsed=time.monotonic() - started)
            except (urllib.error.URLError, TimeoutError, ConnectionError, OSError, ValueError, http.client.HTTPException) as e:
                # http.client 오류(잘린 응답·잘못된 상태줄·주소)를 놓치면 하위 페이지 하나가 확인된 본 페이지 전체를 실패로 만든다.
                return Response(url, current, 0, error=f"{type(e).__name__}: {e}"[:300], outcome="FAILED",
                                elapsed=time.monotonic() - started)
            finally:
                self.latencies.append(time.monotonic() - sent)
        return Response(url, current, 0, error="리다이렉트가 너무 많다", outcome="FAILED")

    def _read(self, url, current, r, max_bytes, started, sent):
        content_type = r.headers.get("Content-Type", "")
        raw, outcome = read_limited(r, max_bytes, sent + REQUEST_DEADLINE_SECONDS)
        if outcome == "TOO_LARGE":
            return Response(url, current, r.status, content_type, error="본문이 너무 크다", outcome="TOO_LARGE")
        if outcome == "SLOW":
            return Response(url, current, r.status, content_type, error="응답이 기한 안에 끝나지 않았다",
                            outcome="FAILED")
        encoding = (r.headers.get("Content-Encoding") or "").lower()
        try:
            raw = inflate(raw, encoding, max_bytes)
        except (OSError, EOFError, zlib.error) as e:
            return Response(url, current, r.status, content_type, error=f"압축 해제 실패: {e}"[:300], outcome="FAILED")
        if raw is None:
            return Response(url, current, r.status, content_type, error="풀면 너무 크다", outcome="TOO_LARGE")
        self.stats["bytes"] += len(raw)
        response = Response(url, current, r.status, content_type, raw, etag=r.headers.get("ETag"),
                            last_modified=r.headers.get("Last-Modified"),
                            content_hash=hashlib.sha256(raw).hexdigest(), elapsed=time.monotonic() - started,
                            headers=dict(r.headers.items()))
        kind = content_type.split(";")[0].strip().lower()
        if kind in HTML_TYPES or (not kind and raw.lstrip()[:1] == b"<"):
            response.text = decode(raw, content_type)
        elif kind != PDF_TYPE and not url.endswith("/robots.txt"):
            response.outcome = "NOT_HTML"
        return response

    def _back_off(self, host, retry_after):
        """접근을 거부한 호스트에는 다음 요청을 늦춘다. Retry-After(초)가 있으면 그만큼, 없으면 REFUSAL_BACKOFF_SECONDS."""
        try:
            delay = float(retry_after) if retry_after else REFUSAL_BACKOFF_SECONDS
        except ValueError:
            delay = REFUSAL_BACKOFF_SECONDS
        with self._lock:
            self._host_next[host] = max(self._host_next.get(host, 0.0),
                                        time.monotonic() + min(max(delay, REFUSAL_BACKOFF_SECONDS), MAX_BACKOFF_SECONDS))
            self.stats["refusal_backoffs"] = self.stats.get("refusal_backoffs", 0) + 1

    def next_slot(self, host):
        """host에 다음 요청을 보낼 수 있는 시각(time.monotonic 기준)."""
        with self._lock:
            return self._host_next.get(host, 0.0)

    def _wait_turn(self, host):
        with self._lock:
            lock = self._host_locks.setdefault(host, threading.Lock())
        with lock:
            wait = self._host_next.get(host, 0) - time.monotonic()
            if wait > 0:
                time.sleep(wait)
                with self._lock:
                    self.stats["host_wait_seconds"] += wait
            with self._lock:
                self._host_next[host] = max(self._host_next.get(host, 0.0), time.monotonic() + self.host_interval)


class _Redirect(Exception):
    def __init__(self, location):
        super().__init__(location)
        self.location = location


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """리다이렉트마다 대상 주소가 공인 주소인지 다시 보려고 직접 따라간다."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise _Redirect(newurl)
