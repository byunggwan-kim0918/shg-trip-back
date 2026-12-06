"""이전 사본의 Commons 대표 사진을 동일한 장소의 검증 대기열로 이관한다."""
import argparse
from collections import Counter
import json
import re

import psycopg

from .images import reusable


def transfer(source, target, country, apply=False):
    if not re.fullmatch("[A-Z]{2}", country):
        raise ValueError("ISO country required")
    for db in (source, target):
        if db.info.host not in {"localhost", "127.0.0.1", "::1"}:
            raise ValueError("local copies only")
    if apply and not re.fullmatch("trip_photo_[a-z0-9_]+", target.info.dbname):
        raise ValueError("apply requires a trip_photo_ copy")
    if source.info.dbname == target.info.dbname:
        raise ValueError("separate target required")
    source.execute("SET TRANSACTION READ ONLY")
    result = Counter()
    with source.cursor(name="legacy_photos") as cursor:
        cursor.execute("""
            SELECT fsq_place_id, wikidata_id, latitude, longitude, image_url, image_source_url,
                   image_license, image_credit, count(*) OVER (PARTITION BY fsq_place_id)
            FROM places WHERE country=%s AND active AND merged_into_id IS NULL AND image_url IS NOT NULL
              AND image_wikidata_id=wikidata_id AND fsq_place_id IS NOT NULL
            """, (country,))
        for fsq, qid, lat, lon, url, page, license_name, credit, n in cursor:
            result["examined"] += 1
            info = {"thumburl": url, "descriptionurl": page, "extmetadata": {
                "LicenseShortName": {"value": license_name}, "Artist": {"value": credit}}}
            if n != 1 or not reusable(info) or not re.fullmatch("Q[1-9][0-9]{0,13}", qid):
                result["held"] += 1
                continue
            rows = target.execute("""
                SELECT id FROM places WHERE active AND merged_into_id IS NULL AND country=%s
                AND fsq_place_id=%s AND wikidata_id=%s AND latitude=%s AND longitude=%s
                AND image_url IS NULL LIMIT 2""" + (" FOR UPDATE" if apply else ""), (country, fsq, qid, lat, lon)).fetchall()
            if len(rows) != 1:
                result["unmatched"] += 1
                continue
            result["matched"] += 1
            if apply:
                result["queued"] += target.execute("""
                    INSERT INTO place_images(place_id,url,source,page_url,usage,license,credit,match_basis,status,score)
                    VALUES (%s,%s,'commons',%s,'SERVE',%s,%s,%s,'UNCHECKED',0.9)
                    ON CONFLICT(place_id,url) DO NOTHING""",
                    (rows[0][0], url, page, license_name, credit, "p18:" + qid)).rowcount
    return dict(result)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True)
    parser.add_argument("--target", required=True)
    parser.add_argument("--country", required=True)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    if not all(re.fullmatch("trip_[a-z0-9_]+", name) for name in (args.source, args.target)):
        parser.error("local database names only")
    with psycopg.connect(host="127.0.0.1", dbname=args.source) as src, psycopg.connect(
            host="127.0.0.1", dbname=args.target) as dst:
        print(json.dumps(transfer(src, dst, args.country, args.apply)))
