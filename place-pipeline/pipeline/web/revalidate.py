"""
이미 판정한 검색·사이트 목록 연결을 지금 판정 규칙(subject.py)으로 저장된 제목·발췌에서 다시 본다. 전국을 다시 받지 않는다.
  거절    제목 첫 조각의 주체가 다른 대상·유형이면 연결을 REJECTED로 두고 그 페이지 사실을 대체됨으로 둔다. 사유와 규칙 판을 남긴다
  후보    여러 장소를 묶은 글이면 연결은 두고 사실은 쓰지 않는다
  다시    저장 발췌로는 확정할 수 없는 판정(제목에 이름 없음·주소 충돌)은 판정을 비워 다음 수집이 원문을 받아 다시 판정한다
  공유    한 페이지가 서로 다른 지역 장소 여럿에 확정돼 있으면 제목 주체가 아닌 장소의 연결은 거절한다
  되살림  예전 규칙 판으로 거절한 연결이 지금 규칙으로 거절 사유가 없으면 판정을 비워 다시 받게 한다
받지 않는 종류(hosts.NO_FETCH_KINDS)로 바뀐 호스트의 연결도 종류를 맞추고 그 사실을 거둔다. 다른 출처가 준 같은 사실은 그대로다.
규칙 판(fingerprint)이 바뀌면 수집 주기 revalidate 작업이 다시 돈다.

실행: .venv/bin/python -m pipeline.web.revalidate --country JP [--dry-run]   (DSN은 나라 설정 database.dsn_env)
"""
from __future__ import annotations

import argparse
import hashlib
import os
import re
from collections import Counter
from functools import lru_cache

from . import queue, subject
from .hosts import HostKinds, NO_FETCH_KINDS
from .parse import Page

RULES_VERSION = "1"
_BRACKETS = re.compile(r"[（(【\[]([^）)】\]]*)[）)】\]]")


@lru_cache(maxsize=1)
def fingerprint():
    """판정 낱말표·판정 코드·호스트 표·이 모듈 판의 지문. 하나라도 바뀌면 다시 판정한다."""
    from . import hosts, match
    from ..evidence import _URL_HOSTS_FILE as URL_HOSTS_FILE
    digest = hashlib.sha256(RULES_VERSION.encode())
    for path in (subject._WORDS_FILE, subject.__file__, match.__file__, hosts._WEB_HOSTS_FILE, URL_HOSTS_FILE, __file__):
        with open(path, "rb") as f:
            digest.update(f.read())
    return digest.hexdigest()[:16]


def names_of(row):
    name = row["name"] or ""
    out = [name, _BRACKETS.sub("", name).strip(), *_BRACKETS.findall(name), row.get("name_ko")]
    return [n for n in dict.fromkeys(x.strip() for x in out if x and x.strip())]


def run(store, country, dry_run=False, log=print):
    stats = Counter()
    conn = store.conn
    version = fingerprint()
    stats.update(_no_fetch_kinds(store, country, dry_run))
    rows = conn.execute("""
        SELECT s.place_id, s.page_id, s.status, s.reject_reason, p.name, p.name_ko, p.address, p.place_role, p.phone, p.region,
               w.title, w.text_excerpt
        FROM place_web_sources s JOIN places p ON p.id = s.place_id JOIN web_pages w ON w.id = s.page_id
        WHERE p.country = %s AND (s.discovered_by LIKE 'search:%%' OR s.discovered_by LIKE 'site:%%')
          AND (s.status = 'CONFIRMED' OR (s.reject_reason LIKE 'subject:%%' AND s.rules_version IS DISTINCT FROM %s))""",
                        (country, version)).fetchall()
    columns = ("place_id", "page_id", "status", "reason", "name", "name_ko", "address", "place_role", "phone", "region", "title",
               "excerpt")
    links = [dict(zip(columns, r)) for r in rows]
    stats["checked"] = sum(1 for x in links if x["status"] == "CONFIRMED")
    stats["rechecked_rejected"] = len(links) - stats["checked"]
    decisions = {}
    for link in links:
        page = Page(title=link["title"] or "", lines=[x for x in (link["excerpt"] or "").split("\n") if x.strip()])
        verdict, why = subject.check(page, link, names_of(link))
        if verdict == "REGION" or why == "name_not_in_title":
            # 저장 발췌는 사실 줄 위주(하위 페이지 발췌일 수도 있다)라 이름·전화·주소가 빠질 수 있다. 원문으로 다시 판정한다.
            verdict = "AGAIN"
        if link["status"] != "CONFIRMED":
            if verdict in ("OK", "AGAIN"):
                decisions[(link["place_id"], link["page_id"])] = ("RESTORE", why)
            elif f"subject:{why}" != link["reason"]:
                decisions[(link["place_id"], link["page_id"])] = (verdict, why)
            continue
        if verdict != "OK":
            decisions[(link["place_id"], link["page_id"])] = (verdict, why)
    confirmed = [x for x in links if x["status"] == "CONFIRMED"]
    for key in _shared_across_regions(confirmed):
        decisions.setdefault(key, ("OTHER", "shared_other_region"))
    stats.update(Counter(f"verdict.{v}:{w.split(':')[0]}" for v, w in decisions.values()))
    stats["facts_at_risk"] = _facts_of(conn, [k for k, (v, _) in decisions.items() if v not in ("AGAIN", "RESTORE")])
    if dry_run:
        log(f"재검증(dry-run) {dict(stats)}")
        return dict(stats)
    before = _active_claims(conn, country)
    again = []
    for (place_id, page_id), (verdict, why) in decisions.items():
        if verdict in ("AGAIN", "RESTORE"):
            conn.execute("UPDATE place_web_sources SET status = CASE WHEN status = 'REJECTED' THEN 'CANDIDATE' ELSE status END, "
                         "match_score = NULL, reject_reason = NULL, rules_version = NULL WHERE place_id = %s AND page_id = %s",
                         (place_id, page_id))
            again.append(place_id)
        else:
            store.set_link_status(place_id, page_id, "CANDIDATE" if verdict == "MULTI" else "REJECTED", 0.0)
            store.mark_rejection(place_id, page_id, f"subject:{why}", version)
    stats["queued_again"] = queue.mark_url_found(conn, sorted(set(again)))
    after = _active_claims(conn, country)
    stats.update({f"superseded.{field}": before[field] - after.get(field, 0) for field in before
                  if before[field] - after.get(field, 0)})
    log(f"재검증 {dict(stats)}")
    return dict(stats)


def _no_fetch_kinds(store, country, dry_run):
    """호스트 표가 받지 않는 종류로 바꾼 사이트의 연결은 종류를 맞추고 사실을 거둔다(hotpepper.jp 같은 API 전용 사이트)."""
    kinds = HostKinds()
    rows = store.conn.execute("""
        SELECT DISTINCT s.place_id, w.url, s.kind FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id
        JOIN places p ON p.id = s.place_id AND p.country = %s""", (country,)).fetchall()
    places = {place_id for place_id, url, kind in rows if kinds.kind(url) in NO_FETCH_KINDS and kind != kinds.kind(url)}
    if not places or dry_run:
        return {"no_fetch_kind.places": len(places)}
    before = sum(_active_claims(store.conn, country).values())
    changed = store.reclassify(kinds, sorted(places))
    return {"no_fetch_kind.places": len(places), "no_fetch_kind.links": changed,
            "no_fetch_kind.superseded": before - sum(_active_claims(store.conn, country).values())}


def _shared_across_regions(links):
    """subject.shared_outliers를 페이지마다 부른다. [(장소 id, 페이지 id)]."""
    by_page = {}
    for link in links:
        by_page.setdefault(link["page_id"], []).append(link)
    out = []
    for page_id, group in by_page.items():
        linked = [(g["place_id"], names_of(g), g["region"]) for g in group]
        out += [(place_id, page_id) for place_id in subject.shared_outliers(group[0]["title"], linked)]
    return out


def _facts_of(conn, keys):
    if not keys:
        return 0
    return conn.execute("""
        SELECT count(*) FROM place_fact_claims c JOIN web_pages w ON c.source_ref IN (w.url, w.final_url)
        JOIN unnest(%s::bigint[], %s::bigint[]) AS k(place_id, page_id) ON k.place_id = c.place_id AND k.page_id = w.id
        WHERE c.superseded_at IS NULL""", ([k[0] for k in keys], [k[1] for k in keys])).fetchone()[0]


def _active_claims(conn, country):
    return dict(conn.execute("""
        SELECT c.field, count(*) FROM place_fact_claims c JOIN places p ON p.id = c.place_id AND p.country = %s
        WHERE c.superseded_at IS NULL GROUP BY 1""", (country,)).fetchall())


def main():
    from .. import countries
    from .store import Store
    parser = argparse.ArgumentParser()
    parser.add_argument("--country", required=True)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    config = countries.load(args.country)
    print(run(Store.connect(os.environ[config.database["dsn_env"]]), config.code, args.dry_run))


if __name__ == "__main__":
    main()
