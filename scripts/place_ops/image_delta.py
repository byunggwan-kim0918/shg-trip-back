"""확정된 사진만 현재 카탈로그에 증분 반영한다."""

import re
from urllib.parse import urlsplit

from apply_release import PAID_LOCK
from report_worker import SHA, digest, require

MAX_ROWS = 500
IMAGE_TYPES = {"image/jpeg", "image/png", "image/webp"}


def https_url(value):
    require(isinstance(value, str) and 0 < len(value) <= 2000)
    require(not any(char.isspace() or ord(char) < 32 or char == "\\" for char in value))
    url = urlsplit(value)
    require(url.scheme == "https" and url.hostname
            and re.fullmatch(r"(?:[a-z0-9-]{1,63}[.])+[a-z][a-z0-9-]{1,62}", url.hostname)
            and not url.hostname.endswith((".local", ".localhost", ".internal"))
            and url.username is None and url.password is None and url.port in (None, 443))


def validated_rows(spec, manifest):
    require(manifest["schema"] == 1 and manifest["country"] == spec["country"])
    require(manifest["pin"] == [spec["generation"], spec["catalog"], spec["catalog_version"]])
    require(manifest["reviewed"] is True and 0 < len(manifest["photos"]) <= MAX_ROWS)
    seen = set()
    for photo in manifest["photos"]:
        provider, separator, source_id = photo["ref"].partition(":")
        require(separator and re.fullmatch(r"[a-z0-9_-]{1,16}", provider) and 0 < len(source_id) <= 64)
        require(photo["country"] == spec["country"] and photo["apply"] is True
                and photo["live_recheck_required"] is False and photo["status"] == "APPROVED")
        require(photo["action"] in ("new_cover", "complete_attribution", "reuse_if_not_present"))
        require(photo["usage"] == "SERVE" and re.fullmatch(SHA, photo["sha256"]))
        https_url(photo["url"])
        https_url(photo["page"])
        require(all(isinstance(photo[key], str) and 0 < len(photo[key]) <= limit
                    for key, limit in (("provider", 16), ("basis", 24), ("license", 64), ("credit", 255))))
        require(photo["mime"] in IMAGE_TYPES and all(type(photo[key]) is int and 0 < photo[key] < 2**31
                    for key in ("width", "height", "bytes")))
        require(photo["old_url_sha256"] is None or re.fullmatch(SHA, photo["old_url_sha256"]))
        if photo["action"] != "new_cover":
            require(photo["old_url_sha256"] is not None)
        key = (provider, source_id, photo["url"])
        require(key not in seen)
        seen.add(key)
        yield provider, source_id, photo


def apply_images(conn, spec, manifest):
    """기존 대표·갤러리를 유지하고 승인한 사진만 추가한다."""
    rows = list(validated_rows(spec, manifest))
    counts = dict(covers=0, attribution=0, gallery=0, unchanged=0, held=0)
    with conn.transaction():
        conn.execute("SET LOCAL statement_timeout='15s'")
        conn.execute("SET LOCAL lock_timeout='2s'")
        require(conn.execute("SELECT pg_try_advisory_xact_lock(%s::bigint)", (PAID_LOCK,)).fetchone()[0])
        require(conn.execute("SELECT pg_try_advisory_xact_lock(hashtext(%s))",
                             (f"place-cycle:{spec['country']}",)).fetchone()[0])
        current = conn.execute("""
            SELECT generation,sha256,object_version FROM place_catalog_releases WHERE country=%s
        """, (spec["country"],)).fetchone()
        require(current == tuple(manifest["pin"]))
        for provider, key, photo in rows:
            place = conn.execute("""
                SELECT p.id,p.image_url,p.image_source_url,p.image_license,p.image_credit
                FROM place_source_refs r JOIN places p ON p.id=r.place_id
                WHERE r.source=%s AND r.source_record_id=%s
                  AND p.country=%s AND p.active AND p.merged_into_id IS NULL
                FOR UPDATE OF p
            """, (provider, key, spec["country"])).fetchone()
            if place is None:
                counts["held"] += 1
                continue
            place_id, url, page, license_name, credit = place
            current_sha = digest(url.encode()) if url else None
            action = photo["action"]
            if action == "new_cover" and url == photo["url"] and (page, license_name, credit) == (
                photo["page"], photo["license"], photo["credit"]
            ):
                counts["unchanged"] += 1
            elif current_sha != photo["old_url_sha256"]:
                counts["held"] += 1
            elif action == "new_cover" and url is None:
                conn.execute("""
                    UPDATE places SET image_url=%s,image_source_url=%s,image_license=%s,image_credit=%s
                    WHERE id=%s
                """, (photo["url"], photo["page"], photo["license"], photo["credit"], place_id))
                counts["covers"] += 1
            elif action == "complete_attribution" and url == photo["url"] and all(
                not existing or existing == photo[key]
                for existing, key in ((page, "page"), (license_name, "license"), (credit, "credit"))
            ):
                if page and license_name and credit:
                    counts["unchanged"] += 1
                else:
                    conn.execute("""
                        UPDATE places SET image_source_url=%s,image_license=%s,image_credit=%s WHERE id=%s
                    """, (photo["page"], photo["license"], photo["credit"], place_id))
                    counts["attribution"] += 1
            elif action == "reuse_if_not_present" and url != photo["url"]:
                inserted = conn.execute("""
                    INSERT INTO place_images(place_id,url,source,page_url,usage,license,credit,width,height,
                                             bytes,content_type,match_basis,status,checked_at,display_rank)
                    SELECT %s,%s,%s,%s,'SERVE',%s,%s,%s,%s,%s,%s,%s,'OK',now(),
                           coalesce(max(display_rank),0)+1 FROM place_images WHERE place_id=%s
                    ON CONFLICT (place_id,url) DO NOTHING
                """, (place_id, photo["url"], photo["provider"], photo["page"], photo["license"], photo["credit"],
                      photo["width"], photo["height"], photo["bytes"], photo["mime"], photo["basis"], place_id)).rowcount
                counts["gallery" if inserted else "unchanged"] += 1
            else:
                counts["held"] += 1
    return counts
