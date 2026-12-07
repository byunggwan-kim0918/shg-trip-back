"""장소 담당의 고정 산출물을 물리 전환에 사용할 선정 매니페스트로 검증한다."""

import argparse
import json
from pathlib import Path, PurePosixPath
import re

from apply_release import membership
from report_worker import SHA, digest, encode, report_bundle, require

FORMAT = "place-physical-selection-v1"
POLICY_VERSION = r"[a-z0-9][a-z0-9._-]{0,127}"
FIELDS = (
    "country", "selected", "catalog_rows", "catalog", "selection", "membership",
    "policy", "policy_version", "policy_manifest", "selection_logic_sha256", "handoff_checksums",
)


def checked_files(folder, expected_sha, checksums=None):
    raw = (checksums or folder / "SHA256SUMS").read_bytes()
    require(digest(raw) == expected_sha)
    files = {}
    for line in raw.decode("utf-8").splitlines():
        hash_value, name = line.split("  ", 1)
        path = PurePosixPath(name)
        require(re.fullmatch(SHA, hash_value) and path.parts and not path.is_absolute()
                and ".." not in path.parts and path.as_posix() == name and name not in files)
        actual = (folder / name).resolve(strict=True)
        require(actual == folder / name and actual.is_file())
        require(report_bundle.checksum(actual) == hash_value)
        files[name] = hash_value
    return files


def validate_fields(spec):
    require(re.fullmatch(r"[A-Z]{2}", spec["country"]))
    require(re.fullmatch(POLICY_VERSION, spec["policy_version"]))
    require(type(spec["selected"]) is int and type(spec["catalog_rows"]) is int
            and 0 < spec["selected"] <= spec["catalog_rows"])
    for name in ("catalog", "selection", "membership", "policy", "policy_manifest",
                 "selection_logic_sha256", "handoff_checksums"):
        require(re.fullmatch(SHA, spec[name]))


def catalog_counts(db, catalog):
    return db.execute("SELECT count(*),count(*) FILTER (WHERE in_postgres_core) FROM read_parquet(?)",
                      [str(catalog)]).fetchone()


def verify_membership(folder, code, catalog, selection, core_membership):
    import duckdb

    require(membership(selection, code, parquet=False) == core_membership
            and membership(catalog, code, parquet=True) == core_membership)
    with duckdb.connect(config={"threads": 1, "memory_limit": "384MB"}) as db:
        total, selected = catalog_counts(db, catalog)
        selected_core_export = db.execute("""
            WITH catalog_ids AS (
              SELECT archive_place_id AS id FROM read_parquet(?) WHERE in_postgres_core
            ), provided_ids AS (
              SELECT id FROM read_parquet(?) WHERE country=? AND valid
            )
            SELECT count(*),count(DISTINCT id),
              (SELECT count(*) FROM (
                (SELECT id FROM catalog_ids EXCEPT SELECT id FROM provided_ids)
                UNION ALL (SELECT id FROM provided_ids EXCEPT SELECT id FROM catalog_ids)
              ))
            FROM provided_ids
        """, [str(catalog), str(folder / "core.parquet"), code]).fetchone()
        require(selected_core_export == (selected, selected, 0))
    return total, selected


def prepare(folder, expected_sha):
    folder = folder.resolve(strict=True)
    files = checked_files(folder, expected_sha)
    handoff = json.loads((folder / "handoff.json").read_bytes())
    code, policy_version = handoff["country"], handoff["version"]
    require(re.fullmatch(r"[A-Z]{2}", code) and handoff["mode"] == "report"
            and handoff["apply_allowed"] is False)
    proof = json.loads((folder / "catalog-proof.json").read_bytes())
    catalog_name = f"catalog/{code.lower()}.parquet"
    catalog, selection = folder / catalog_name, folder / "selection.csv"
    require(proof["policy"] == policy_version and proof["new_sha256"] == files[catalog_name]
            and proof["selection_sha256"] == files["selection.csv"]
            and proof["rank_sha256"] == files["rank.sql"]
            and proof["historic_sha256"] == files["demand.json"])
    require(proof["before"][:2] == proof["after"][:2] and proof["before"][3:] == proof["after"][3:])
    core_membership = (folder / "membership.sha256").read_text().strip()
    require("membership.sha256" in files)
    total, selected = verify_membership(folder, code, catalog, selection, core_membership)
    require(total == proof["after"][0] and selected == proof["after"][2])

    result = dict(
        format=FORMAT, country=code, selected=selected, catalog_rows=total,
        catalog=files[catalog_name], selection=files["selection.csv"], membership=core_membership,
        policy=files["targets.proposed.json"], policy_version=policy_version,
        policy_manifest=files["handoff.json"], selection_logic_sha256=proof["engine_sha256"],
        handoff_checksums=expected_sha, handoff_files=len(files),
        evidence={name: files[name] for name in (
            "catalog-proof.json", "core.parquet", "rank.py", "rank.sql", "demand.json",
        )},
    )
    result["evidence"].update(
        (name, files[name]) for name in (f"{code}-representative.json", "image-archive.parquet", "archive-links.json")
        if name in files
    )
    validate_fields(result)
    return result


def prepare_release(folder, expected_sha, checksums, release_sha):
    folder = folder.resolve(strict=True)
    files = checked_files(folder, expected_sha, checksums)
    require(files["release.json"] == release_sha)
    release = json.loads((folder / "release.json").read_bytes())
    code = release["country"]
    require(re.fullmatch(r"[A-Z]{2}", code) and release["mode"] == "report"
            and release["deployment_approved"] is False)
    catalog_name = f"catalog/{code.lower()}.parquet"
    require(files[catalog_name] == release["catalog"] and files["selection.csv"] == release["selection"])
    require("core.parquet" in files)
    total, count = verify_membership(folder, code, folder / catalog_name, folder / "selection.csv",
                                     release["membership"])
    require((total, count) == (release["content_check"][0], release["selected"]))
    result = dict(
        format=FORMAT, country=code, selected=count, catalog_rows=total,
        catalog=release["catalog"], selection=release["selection"], membership=release["membership"],
        policy=release["policy"], policy_version=release["version"],
        policy_manifest=release_sha, selection_logic_sha256=release["selection_logic_sha256"],
        handoff_checksums=expected_sha, handoff_files=len(files),
        evidence={name: value for name, value in files.items() if name not in (catalog_name, "selection.csv")},
    )
    validate_fields(result)
    return result


def verify(raw, spec):
    require(digest(raw) == spec["report"])
    manifest = json.loads(raw)
    require(encode(manifest) == raw and manifest["format"] == FORMAT)
    validate_fields(manifest)
    require(all(manifest[field] == spec[field] for field in FIELDS))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("checksums_sha256")
    parser.add_argument("output", type=Path)
    parser.add_argument("--checksums-file", type=Path)
    parser.add_argument("--release-sha256")
    args = parser.parse_args()
    if args.release_sha256:
        manifest = prepare_release(args.folder, args.checksums_sha256, args.checksums_file, args.release_sha256)
    else:
        require(args.checksums_file is None)
        manifest = prepare(args.folder, args.checksums_sha256)
    data = encode(manifest)
    with args.output.open("xb") as file:
        file.write(data)
    print(digest(data))
