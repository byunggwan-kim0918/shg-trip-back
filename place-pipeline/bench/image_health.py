"""
저장된 장소 사진 주소의 상태 표본: 열리는지(BROKEN·NOT_IMAGE), 폭 400px 미만(TOO_SMALL)인지, 호스트별로 센다.
앞 64KB만 받는다(pipeline/web/images.probe). 실행: .venv/bin/python bench/image_health.py --dsn ... --limit 200
"""
import argparse
import json
import os
import sys
import time
from collections import Counter

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from pipeline.web import images  # noqa: E402
from pipeline.web.hosts import host_of  # noqa: E402
from pipeline.web.store import Store  # noqa: E402


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dsn", required=True)
    parser.add_argument("--limit", type=int, default=200)
    parser.add_argument("--out")
    args = parser.parse_args()
    store = Store.connect(args.dsn)
    rows = store.conn.execute("""SELECT id, image_url, place_role FROM places WHERE active AND image_url IS NOT NULL
                                 ORDER BY md5(id::text) LIMIT %s""", (args.limit,)).fetchall()
    c = Counter()
    for _, url, role in rows:
        status, _, width, _, _, _ = images.probe(url)
        host = host_of(url)
        c[f"{host}.{status}"] += 1
        c[status] += 1
        if width:
            c["with_width"] += 1
            c["width_sum"] += width
        time.sleep(0.3)
    result = dict(sorted(c.items()))
    print(json.dumps(result, ensure_ascii=False, indent=1))
    if args.out:
        with open(args.out, "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
