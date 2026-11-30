"""
HTML 한 장을 본문 블록·링크·이미지·JSON-LD·메타 태그로 나눈다(표준 라이브러리 HTMLParser).
표·목록의 한 칸은 한 줄로 끊어 "営業時間 | 9:00～17:00"처럼 이름과 값이 한 줄에 남게 한다.
"""
from __future__ import annotations

import html
import json
import re
from dataclasses import dataclass, field
from html.parser import HTMLParser

_SKIP = {"script", "style", "noscript", "template", "svg", "iframe", "head"}
_BLOCK = {"p", "div", "section", "article", "li", "ul", "ol", "dl", "table", "h1", "h2", "h3", "h4", "h5", "h6",
          "header", "footer", "main", "aside", "nav", "form", "blockquote", "pre", "address", "br", "hr",
          "figcaption", "caption"}
_CELL = {"td", "th", "dt", "dd"}
_BACKGROUND = re.compile(r"background(?:-image)?\s*:[^;]*url\(\s*['\"]?([^'\")]+)", re.I)
_IMAGE_FILE = re.compile(r"\.(?:jpe?g|png|webp)(?:\?|$)", re.I)
_SPACES = re.compile(r"[ \t 　]+")


@dataclass
class Link:
    href: str
    text: str


@dataclass
class Image:
    src: str
    alt: str = ""
    width: int | None = None
    height: int | None = None


@dataclass
class Page:
    title: str = ""
    lines: list = field(default_factory=list)
    links: list = field(default_factory=list)
    images: list = field(default_factory=list)
    json_ld: list = field(default_factory=list)
    meta: dict = field(default_factory=dict)
    lang: str = ""
    script_bytes: int = 0
    headings: list = field(default_factory=list)

    @property
    def text(self):
        return "\n".join(self.lines)


class _Parser(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.page = Page()
        self._skip_depth = 0
        self._in_title = False
        self._json_ld = None
        self._script = False
        self._line = []
        self._row = []
        self._link = None
        self._cell_depth = 0
        self._heading = None

    def handle_starttag(self, tag, attrs):
        a = {k: (v or "") for k, v in attrs}
        if tag == "html" and a.get("lang"):
            self.page.lang = a["lang"].lower()
        if tag == "meta":
            key = (a.get("property") or a.get("name") or a.get("itemprop") or "").lower()
            if key and a.get("content") and key not in self.page.meta:
                self.page.meta[key] = a["content"].strip()
            return
        if tag == "link" and "canonical" in a.get("rel", "").lower() and a.get("href"):
            self.page.meta.setdefault("canonical", a["href"])
            return
        if tag == "script":
            self._script = True
            if "ld+json" in a.get("type", "").lower():
                self._json_ld = []
        if tag == "title":
            self._in_title = True
        if tag in _SKIP:
            self._skip_depth += 1
            return
        if self._skip_depth:
            return
        if tag in ("img", "source"):
            # 지연 로딩 이미지는 src에 자리표시 그림을 두고 실제 주소를 data-* 속성이나 srcset에 둔다.
            src = (_largest(a.get("data-srcset") or a.get("srcset") or "") or a.get("data-src") or a.get("data-lazy-src")
                   or a.get("data-original") or a.get("src") or "")
            if src and not src.startswith("data:"):
                self.page.images.append(Image(src, a.get("alt", "").strip(), _int(a.get("width")), _int(a.get("height"))))
            return
        background = _BACKGROUND.search(a.get("style", ""))
        if background:
            self.page.images.append(Image(background.group(1), a.get("aria-label", "").strip()))
        if tag == "a" and _IMAGE_FILE.search(a.get("href", "")):
            self.page.images.append(Image(a["href"], a.get("title", "").strip()))
        if tag == "a" and a.get("href"):
            self._link = Link(a["href"], "")
        if tag in ("h1", "h2") and len(self.page.headings) < 4:
            self._heading = []
        if tag == "dt" and self._row:
            self._flush_row()
        if tag in _CELL:
            self._cell_depth += 1
        elif tag in _BLOCK:
            # 표 칸 안의 문단·줄바꿈은 칸을 끊지 않아야 이름과 값이 한 줄에 남는다.
            if self._cell_depth:
                self._line.append(" ")
            else:
                self._end_line()
        if tag == "tr":
            self._end_line()
            self._row = []

    def handle_endtag(self, tag):
        if tag == "script":
            self._script = False
            if self._json_ld is not None:
                self._add_json_ld("".join(self._json_ld))
                self._json_ld = None
        if tag == "title":
            self._in_title = False
        if tag in _SKIP:
            self._skip_depth = max(0, self._skip_depth - 1)
            return
        if self._skip_depth:
            return
        if tag in ("h1", "h2") and self._heading is not None:
            text = _SPACES.sub(" ", "".join(self._heading)).strip()
            if text:
                self.page.headings.append(text)
            self._heading = None
        if tag == "a" and self._link is not None:
            self._link.text = _SPACES.sub(" ", self._link.text).strip()
            self.page.links.append(self._link)
            self._link = None
        if tag in _CELL:
            self._cell_depth = max(0, self._cell_depth - 1)
            cell = _SPACES.sub(" ", "".join(self._line)).strip()
            self._line = []
            if cell:
                self._row.append(cell)
        elif tag in ("tr", "dl"):
            self._flush_row()
        elif tag in _BLOCK:
            if self._cell_depth:
                self._line.append(" ")
            else:
                self._end_line()

    def handle_data(self, data):
        if self._json_ld is not None:
            self._json_ld.append(data)
            return
        if self._script:
            self.page.script_bytes += len(data)
            return
        if self._in_title:
            self.page.title += data
            return
        if self._skip_depth:
            return
        self._line.append(data)
        if self._link is not None:
            self._link.text += data
        if self._heading is not None:
            self._heading.append(data)

    def _flush_row(self):
        self._end_line()
        if self._row:
            self.page.lines.append(" | ".join(self._row))
        self._row = []

    def _end_line(self):
        line = _SPACES.sub(" ", "".join(self._line)).strip()
        self._line = []
        if not line:
            return
        self.page.lines.append(line)

    def _add_json_ld(self, raw):
        try:
            data = json.loads(html.unescape(raw.strip()))
        except (ValueError, TypeError):
            return
        for item in data if isinstance(data, list) else [data]:
            if isinstance(item, dict) and isinstance(item.get("@graph"), list):
                self.page.json_ld.extend(x for x in item["@graph"] if isinstance(x, dict))
            elif isinstance(item, dict):
                self.page.json_ld.append(item)

    def close(self):
        super().close()
        self._flush_row()
        self.page.title = _SPACES.sub(" ", self.page.title).strip()


def parse(text):
    parser = _Parser()
    try:
        parser.feed(text)
        parser.close()
    except (AssertionError, ValueError):
        pass
    page = parser.page
    page.lines = [line for line in page.lines if line]
    return page


def looks_script_rendered(page, raw_length):
    """본문 글이 거의 없고 스크립트가 대부분이면 브라우저로 그려야 내용이 나온다."""
    text_chars = sum(len(line) for line in page.lines)
    return text_chars < 200 and (page.script_bytes > 20_000 or raw_length > 30_000)


def _largest(srcset):
    """srcset에서 가장 큰 후보(폭 w·배율 x가 큰 것). 없으면 빈 문자열."""
    best, best_size = "", -1.0
    for part in srcset.split(","):
        bits = part.strip().split()
        if not bits:
            continue
        size = 1.0
        if len(bits) > 1:
            try:
                size = float(bits[1].rstrip("wx"))
            except ValueError:
                size = 1.0
        if size > best_size:
            best, best_size = bits[0], size
    return best


def _int(value):
    try:
        return int(str(value).strip().rstrip("px"))
    except (TypeError, ValueError):
        return None
