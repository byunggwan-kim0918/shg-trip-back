"""
PDF 메뉴판·요금표·안내문의 글을 HTML 페이지와 같은 Page로 바꾼다. 글자 층이 있는 PDF만 읽고, 스캔 그림뿐인 PDF는 빈 결과다.
앞 MAX_PAGES쪽만 읽어 큰 문서와 비정상 문서에 드는 시간을 묶는다.
"""
from __future__ import annotations

import io
import logging
import re

from .parse import Page

# 비표준 글꼴 인코딩마다 오류 수준 로그를 남겨 수집 로그를 덮는다. 읽지 못한 글자는 빈 결과로 다룬다.
logging.getLogger("pypdf").setLevel(logging.CRITICAL)

MAX_PAGES = 8
MAX_CHARS = 60000
_SPACES = re.compile(r"[ \t　]+")


def page_of(body, title=""):
    """PDF 본문 → Page(줄 목록). 읽을 글이 없거나 읽지 못하면 None."""
    try:
        from pypdf import PdfReader
    except ImportError:
        return None
    try:
        reader = PdfReader(io.BytesIO(body))
        if reader.is_encrypted:
            return None
        chunks, size = [], 0
        for page in reader.pages[:MAX_PAGES]:
            text = page.extract_text() or ""
            chunks.append(text)
            size += len(text)
            if size >= MAX_CHARS:
                break
    except Exception:  # noqa: BLE001 - 깨진·비정상 PDF는 읽을 것이 없는 문서로 둔다
        return None
    lines = [_SPACES.sub(" ", line).strip() for line in "\n".join(chunks)[:MAX_CHARS].splitlines()]
    lines = [line for line in lines if line]
    if not lines:
        return None
    # 문서 정보의 제목은 "Microsoft Word - 料金表.docx"처럼 편집 파일 이름인 경우가 많아 본문 첫 줄을 쓴다.
    return Page(title=(title or lines[0])[:200], lines=lines)
