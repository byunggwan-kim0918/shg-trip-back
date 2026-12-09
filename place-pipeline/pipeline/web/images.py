"""
장소 사진 후보. 출처마다 쓸 수 있는 방식(usage)을 따로 단다.
  SERVE      위키미디어 공용 자유 라이선스·관광공사 공공누리: 주소를 그대로 보여 준다
  PREVIEW    확인된 공식·관광기관 페이지가 공유용으로 내건 대표 이미지(og:image·JSON-LD image): 메신저 링크 미리보기처럼
             원본 주소를 그대로 걸고 사이트 이름·원본 페이지 링크를 함께 보인다. 내려받거나 고치지 않는다
  CANDIDATE  페이지 안 다른 이미지와 안내·참고 사이트의 이미지: 이용 조건을 알 수 없어 보여 주지 않는다
크기·형식은 앞부분 바이트만 받아 읽는다. 원본 파일은 저장하지 않는다.
"""
from __future__ import annotations

import json
import re
import struct
import time
import urllib.parse
import urllib.request
from dataclasses import dataclass

from ..names import exact_key
from ..wikidata import USER_AGENT
from .fetch import MAX_INLINE_WAIT_SECONDS, BlockedHost, UnknownHost, check_public, pinned_opener, read_limited, request_url
from .match import name_keys

COMMONS_API = "https://commons.wikimedia.org/w/api.php"
THUMB_WIDTH = 960
MIN_WIDTH = 400
PREVIEW_LICENSE = "공식 사이트 미리보기"
GEO_RADIUS_METERS = 300
PROBE_BYTES = 65536
PROBE_DEADLINE_SECONDS = 20
_FREE_LICENSE = re.compile(r"(?:CC0(?: 1[.]0)?|Public domain|PD|CC[ -]BY(?:-SA)? [1-4][.][05](?: [a-z]{2})?|KOGL Type [13])", re.I)


def reusable(info):
    meta = info.get("extmetadata", {})
    license_name = _plain(meta.get("LicenseShortName", {}).get("value", ""))
    author = _plain(meta.get("Artist", {}).get("value", ""))
    return bool(_FREE_LICENSE.fullmatch(license_name)
                and (author or license_name.lower().startswith(("cc0", "public domain", "pd")))
                and (info.get("descriptionurl") or "").startswith("https://commons.wikimedia.org/wiki/File:")
                and (info.get("thumburl") or info.get("url") or "").startswith(
                    ("https://upload.wikimedia.org/", "https://thumb.wikimedia.org/")))


_LOGO = re.compile(r"logo|icon|favicon|banner|sprite|button|btn|arrow|spacer|blank|loading|noimage|no_image|qr", re.I)


@dataclass
class ImageCandidate:
    url: str
    source: str
    usage: str
    match_basis: str
    page_url: str | None = None
    license: str | None = None
    credit: str | None = None
    width: int | None = None
    height: int | None = None
    score: float = 0.0


SOURCES = {"OFFICIAL": "official_site", "TOURISM": "tourism_site", "REFERENCE": "reference_site", "LISTING": "listing_site"}
# 사진 페이지(갤러리)는 alt에 장소 이름을 적지 않는 일이 흔해, 확인된 사이트의 큰 사진은 이름 없이도 후보로 남긴다.
_GALLERY_PAGE = re.compile(r"gallery|photo|ギャラリー|写真|フォト|갤러리|사진|포토", re.I)


def from_page(page, page_url, kind, names):
    """확인된 페이지의 대표 이미지: og:image → JSON-LD image → 이름이 alt에 든 큰 img → 갤러리 페이지의 큰 img.
    PREVIEW는 장소 고유 사이트·관광기관 페이지의 공유용 대표 이미지뿐이고, 안내·참고 사이트 이미지는 CANDIDATE다."""
    source = SOURCES.get(kind)
    if source is None:
        return []
    preview = kind in ("OFFICIAL", "TOURISM")
    site = (page.meta.get("og:site_name") or page.title or "").strip()[:120] or None
    out = []

    def add(src, basis, score, usage, width=None, height=None):
        # JSON-LD 값은 문자열이 아닐 수 있다(숫자 id·중첩 객체).
        if not isinstance(src, str) or not src or src.startswith("data:") or _LOGO.search(src):
            return
        try:
            url = urllib.parse.urljoin(page_url, src.strip())
        except ValueError:
            return
        if url.lower().startswith(("http://", "https://")) and all(c.url != url for c in out):
            out.append(ImageCandidate(url, source, usage, basis, page_url,
                                      PREVIEW_LICENSE if usage == "PREVIEW" else None,
                                      site if usage == "PREVIEW" else None, width=width, height=height, score=score))

    share = "PREVIEW" if preview else "CANDIDATE"
    add(page.meta.get("og:image") or page.meta.get("og:image:url") or page.meta.get("twitter:image"),
        "og_official" if preview else "og_listing", 0.7, share)
    for item in page.json_ld:
        image = item.get("image") if isinstance(item, dict) else None
        for value in image if isinstance(image, list) else [image]:
            add(value.get("url") if isinstance(value, dict) else value if isinstance(value, str) else None,
                "jsonld_official" if preview else "jsonld_listing", 0.75, share)
    keys = name_keys(names)
    gallery = bool(_GALLERY_PAGE.search(page_url) or _GALLERY_PAGE.search(page.title or ""))
    for img in page.images:
        if len(out) >= 4:
            break
        named = img.alt and any(k in (exact_key(img.alt) or "") for k in keys)
        if named and (img.width or 0) >= MIN_WIDTH // 2:
            add(img.src, "img_alt", 0.6, "CANDIDATE", img.width, img.height)
        elif gallery and preview and ((img.width or 0) >= MIN_WIDTH or img.width is None):
            add(img.src, "gallery", 0.5, "CANDIDATE", img.width, img.height)
    return out


def photo_key(url):
    """같은 Commons 파일의 원본·다른 폭·다른 서버 주소를 한 키로 본다."""
    try:
        parts = urllib.parse.urlsplit(url)
    except ValueError:
        return url
    path = urllib.parse.unquote(parts.path)
    if parts.hostname in ("upload.wikimedia.org", "thumb.wikimedia.org") and path.startswith("/wikipedia/commons/"):
        return "commons:" + path.split("/")[-2 if "/thumb/" in path else -1].replace(" ", "_")
    return url.split("#")[0]


def commons_depicts(qid, names, fetch_json=None):
    """구조화된 피사체 QID와 파일명에 든 장소명이 모두 맞는 사진만 쓴다."""
    if not re.fullmatch(r"Q[1-9][0-9]{0,13}", qid or ""):
        return []
    keys = name_keys(names)
    if not keys:
        return []
    data = (fetch_json or _get_json)({
        "action": "query", "generator": "search", "gsrsearch": "haswbstatement:P180=" + qid,
        "gsrnamespace": 6, "gsrlimit": 5, "prop": "imageinfo", "iiprop": "url|size|extmetadata",
        "iiurlwidth": THUMB_WIDTH, "iiextmetadatafilter": "Artist|LicenseShortName",
        "format": "json", "formatversion": 2})
    if "error" in data:
        raise ValueError("Commons search unavailable")
    found, seen = [], set()
    for page in sorted(data.get("query", {}).get("pages", []), key=lambda p: p.get("index", 0)):
        title = page.get("title", "").removeprefix("File:")
        if not re.search(r"[.](jpg|jpeg|png|webp)$", title, re.I) or _NOT_PHOTO.search(title):
            continue
        stem = title.rsplit(".", 1)[0]
        if not any(k in (exact_key(stem) or "") for k in keys):
            continue
        series = re.sub(r"[-_ ]+[0-9]{4,}$", "", stem)
        for ii in page.get("imageinfo", [])[:1]:
            url = ii.get("thumburl")
            if not url or not reusable(ii) or (ii.get("thumbwidth") or 0) < MIN_WIDTH or series in seen:
                continue
            seen.add(series)
            meta = ii["extmetadata"]
            found.append(ImageCandidate(url.split("?")[0], "commons", "SERVE", "depicts:" + qid,
                                        ii["descriptionurl"], _plain(meta["LicenseShortName"]["value"]),
                                        _plain(meta.get("Artist", {}).get("value", ""))[:200],
                                        ii["thumbwidth"], ii.get("thumbheight"), 0.85))
    return found[:4]


def commons_nearby(lat, lon, names, fetch_json=None):
    """좌표 반경 안 공용 파일 중 파일 이름에 장소 이름이 든 것. 자유 라이선스만 SERVE."""
    fetch_json = fetch_json or _get_json
    keys = name_keys(names)
    if not keys:
        return []
    geo = fetch_json({"action": "query", "list": "geosearch", "gscoord": f"{lat}|{lon}", "gsradius": GEO_RADIUS_METERS,
                      "gsnamespace": 6, "gslimit": 50, "format": "json", "formatversion": 2})
    titles = [g["title"] for g in geo.get("query", {}).get("geosearch", [])
              if not _NOT_PHOTO.search(g["title"]) and any(len(k) >= 3 and k in (exact_key(g["title"].removeprefix("File:").rsplit(".", 1)[0]) or "") for k in keys)
              and re.search(r"\.(jpe?g|png|webp)$", g["title"], re.I)]
    if not titles:
        return []
    info = fetch_json({"action": "query", "titles": "|".join(titles[:10]), "prop": "imageinfo",
                       "iiprop": "url|size|extmetadata", "iiurlwidth": THUMB_WIDTH,
                       "iiextmetadatafilter": "Artist|LicenseShortName", "format": "json", "formatversion": 2})
    out = []
    for page in info.get("query", {}).get("pages", []):
        for ii in page.get("imageinfo", [])[:1]:
            meta = ii.get("extmetadata", {})
            license_name = _plain(meta.get("LicenseShortName", {}).get("value", ""))[:64]
            thumb = ii.get("thumburl") or ii.get("url")
            if not thumb or not license_name or (ii.get("width") or 0) < MIN_WIDTH:
                continue
            usage = "SERVE" if reusable(ii) else "CANDIDATE"
            out.append(ImageCandidate(thumb.split("?")[0], "commons", usage, "commons_geo", ii.get("descriptionurl"),
                                      license_name, _plain(meta.get("Artist", {}).get("value", ""))[:200],
                                      ii.get("thumbwidth") or ii.get("width"), ii.get("thumbheight") or ii.get("height"),
                                      0.65))
    return sorted(out, key=lambda c: -(c.width or 0))[:3]


# 위키백과 대표 그림 중 장소 사진이 아닌 것(지도·위치도·문장·깃발·로고·도식). SVG는 거의 모두 지도·도식이다.
_NOT_PHOTO = re.compile(r"map|地図|位置|location|locator|logo|flag|emblem|seal|symbol|coat_of_arms|紋章|旗|ロゴ|"
                        r"지도|위치|로고|문장|diagram|plan|\.svg$|\.webp$", re.I)
WIKI_BATCH = 50


def wikipedia_lead_images(titles_by_place, lang, fetch_json=None):
    """{place_id: 위키백과 문서 제목} → {place_id: ImageCandidate}. 문서 대표 그림 중 자유 라이선스(pilicense=free)인 공용 파일만
    쓰고, 지도·로고 같은 그림은 뺀다. 라이선스·작성자는 공용 파일 정보에서 다시 읽는다."""
    fetch_json = fetch_json or _get_json
    api = f"https://{lang}.wikipedia.org/w/api.php"
    by_title = {}
    for place_id, title in titles_by_place.items():
        by_title.setdefault(title, []).append(place_id)
    files = {}
    titles = list(by_title)
    for i in range(0, len(titles), WIKI_BATCH):
        data = fetch_json({"action": "query", "format": "json", "formatversion": 2, "prop": "pageimages", "piprop": "name",
                           "pilicense": "free", "redirects": 1, "titles": "|".join(titles[i:i + WIKI_BATCH])}, api)
        back = {n["to"]: n["from"] for n in data.get("query", {}).get("redirects", []) + data.get("query", {}).get("normalized", [])}
        for page in data.get("query", {}).get("pages", []):
            name = page.get("pageimage")
            if name and not _NOT_PHOTO.search(name):
                files[back.get(page["title"], page["title"])] = name
    if not files:
        return {}
    info = {}
    names = sorted(set(files.values()))
    for i in range(0, len(names), WIKI_BATCH):
        data = fetch_json({"action": "query", "titles": "|".join("File:" + n for n in names[i:i + WIKI_BATCH]),
                           "prop": "imageinfo", "iiprop": "url|size|extmetadata", "iiurlwidth": THUMB_WIDTH,
                           "iiextmetadatafilter": "Artist|LicenseShortName", "format": "json", "formatversion": 2})
        for page in data.get("query", {}).get("pages", []):
            for ii in page.get("imageinfo", [])[:1]:
                license_name = _plain(ii.get("extmetadata", {}).get("LicenseShortName", {}).get("value", ""))[:64]
                thumb = ii.get("thumburl") or ii.get("url")
                if thumb and reusable(ii) and (ii.get("width") or 0) >= MIN_WIDTH:
                    info[page["title"].removeprefix("File:").replace(" ", "_")] = ImageCandidate(
                        thumb.split("?")[0], "wikipedia", "SERVE", "wikipedia_lead", ii.get("descriptionurl"), license_name,
                        _plain(ii.get("extmetadata", {}).get("Artist", {}).get("value", ""))[:200],
                        ii.get("thumbwidth") or ii.get("width"), ii.get("thumbheight") or ii.get("height"), 0.7)
    out = {}
    for title, name in files.items():
        c = info.get(name.replace(" ", "_"))
        for place_id in by_title.get(title, []) if c else []:
            out[place_id] = c
    return out


class _PublicRedirects(urllib.request.HTTPRedirectHandler):
    """크롤한 페이지가 준 사진 주소가 리다이렉트로 사설망을 가리키지 못하게 한다."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        parts = urllib.parse.urlsplit(newurl)
        if parts.username is not None or parts.password is not None or parts.port not in (None, 80, 443):
            raise BlockedHost("invalid redirect authority")
        if req.type == "https" and parts.scheme != "https":
            raise BlockedHost("HTTPS downgrade")
        check_public(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def transient(status, error):
    return status == "BROKEN" and not (error or "").startswith(("HTTP Error 404:", "HTTP Error 410:"))


def probe(url, opener=None, resolve=check_public, fetcher=None):
    """(상태, 형식, 폭, 높이, 받은 바이트, 오류). 앞부분만 받아 머리 정보로 크기를 읽는다. 사설망 주소는 BROKEN.
    fetcher를 주면 그 사이트 robots.txt와 호스트 간격도 따른다(금지면 ROBOTS)."""
    try:
        parts = urllib.parse.urlsplit(url)
        if parts.username is not None or parts.password is not None or parts.port not in (None, 80, 443):
            raise BlockedHost("invalid image authority")
        resolve(url)
    except (BlockedHost, UnknownHost, ValueError) as e:
        return "BROKEN", None, None, None, None, str(e)[:120]
    if fetcher is not None:
        if not fetcher.allowed(url):
            return "ROBOTS", None, None, None, None, "robots.txt"
        host = urllib.parse.urlsplit(url).hostname
        if fetcher.next_slot(host) - time.monotonic() > MAX_INLINE_WAIT_SECONDS:
            return "BROKEN", None, None, None, None, "host backing off"
        fetcher._wait_turn(host)
    request = urllib.request.Request(request_url(url), headers={"User-Agent": USER_AGENT, "Range": f"bytes=0-{PROBE_BYTES - 1}"})
    try:
        with (opener or pinned_opener(_PublicRedirects())).open(request, timeout=15) as r:
            content_type = (r.headers.get("Content-Type") or "").split(";")[0].strip().lower()
            head, outcome = read_limited(r, PROBE_BYTES, time.monotonic() + PROBE_DEADLINE_SECONDS, truncate=True)
            if outcome == "SLOW":
                return "BROKEN", content_type, None, None, None, "slow"
            length = r.headers.get("Content-Range", "").rsplit("/", 1)[-1] or r.headers.get("Content-Length")
    except Exception as e:  # noqa: BLE001 - 깨진 주소는 상태로만 남긴다
        return "BROKEN", None, None, None, None, str(e)[:120]
    if not content_type.startswith("image/"):
        return "NOT_IMAGE", content_type, None, None, None, None
    width, height = dimensions(head)
    if not width or not height or width * height > 80_000_000:
        return "NOT_IMAGE", content_type, None, None, None, "unverified raster"
    size = int(length) if length and str(length).isdigit() else None
    if width < MIN_WIDTH or height < 160 or max(width, height) > 3 * min(width, height):
        return "TOO_SMALL", content_type, width, height, size, None
    return "OK", content_type, width, height, size, None


def dimensions(head):
    """JPEG·PNG·GIF·WebP 머리에서 폭·높이."""
    try:
        if head[:8] == b"\x89PNG\r\n\x1a\n":
            return struct.unpack(">II", head[16:24])
        if head[:6] in (b"GIF87a", b"GIF89a"):
            return struct.unpack("<HH", head[6:10])
        if head[:4] == b"RIFF" and head[8:12] == b"WEBP":
            chunk = head[12:16]
            if chunk == b"VP8X":
                return (int.from_bytes(head[24:27], "little") + 1, int.from_bytes(head[27:30], "little") + 1)
            if chunk == b"VP8 ":
                w, h = struct.unpack("<HH", head[26:30])
                return w & 0x3FFF, h & 0x3FFF
            if chunk == b"VP8L":
                bits = int.from_bytes(head[21:25], "little")
                return (bits & 0x3FFF) + 1, ((bits >> 14) & 0x3FFF) + 1
        if head[:2] == b"\xff\xd8":
            i = 2
            while i + 9 <= len(head):
                if head[i] != 0xFF:
                    i += 1
                    continue
                marker = head[i + 1]
                if marker in (0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF):
                    h, w = struct.unpack(">HH", head[i + 5:i + 9])
                    return w, h
                i += 2 + struct.unpack(">H", head[i + 2:i + 4])[0]
    except struct.error:
        pass
    return None, None


def _plain(html_text):
    return re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", html_text or "")).strip()


def _get_json(params, api=COMMONS_API):
    url = api + "?" + urllib.parse.urlencode(params)
    with pinned_opener(_PublicRedirects()).open(urllib.request.Request(url, headers={"User-Agent": USER_AGENT}), timeout=20) as r:
        return json.loads(r.read(4 * 1024 * 1024))
