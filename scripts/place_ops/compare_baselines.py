"""존재하는 격리 사본만 감사한다. 참조 행과 보강 원문은 내보내지 않는다."""

import json
from pathlib import Path
import subprocess


BASES = {
    "KR": ("trip_p5_tourapi_kr_20261202", "trip_core_rebuild_full_kr_final_20261203"),
    "JP": ("trip_p5_winter_road_jp_20261203", "trip_core_rebuild_full_jp_20261203"),
}
LINKS = {"itinerary_steps", "alternative_options", "itineraries", "user_place_wishlists"}


def audit(database):
    sql = Path(__file__).with_name("audit_references.sql").read_bytes().replace(b"'20s'", b"'120s'")
    out = subprocess.run(
        [
            "docker",
            "exec",
            "-i",
            "shg-trip-postgres",
            "psql",
            "-XqAt",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            "weShg",
            "-d",
            database,
        ],
        input=sql,
        capture_output=True,
        check=False,
    )
    if out.returncode:
        raise RuntimeError("격리 참조 집계 실패")
    rows = {}
    enrich = {}
    for line in out.stdout.decode().splitlines():
        name, *counts = line.split("|")
        if name in LINKS:
            refs, orphans, refs_sha, orphans_sha = counts
            rows[name] = {
                "refs": int(refs),
                "orphans": int(orphans),
                "refs_sha": refs_sha,
                "orphan_sha": orphans_sha,
            }
        else:
            places, enriched, embedded = map(int, counts)
            enrich[name] = {"places": places, "enriched": enriched, "embedded": embedded}
    return {"refs": rows, "inventory": enrich}


def compare(before, after):
    if before["refs"] != after["refs"]:
        raise RuntimeError("참조의 개수 또는 대상이 바뀌었다")
    return {
        name: {"references": item["refs"], "orphans": item["orphans"], "new_orphans": 0}
        for name, item in after["refs"].items()
    }


if __name__ == "__main__":
    checks = {}
    for code, (before, after) in BASES.items():
        checks[code] = compare(audit(before), audit(after))
    print(
        json.dumps(
            {
                "rebuild": checks,
                "legacy_isolated": audit("trip_core_rebuild_full_legacy_20261203")["inventory"],
            },
            indent=2,
        )
    )
