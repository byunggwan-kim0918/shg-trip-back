"""Attach a verified read-only core plan to the existing AWS report bundle."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import shutil
import tarfile
import tempfile

import duckdb

from . import catalog
from .core_rebuild import file_hash


def write(path, payload):
    path.write_text(json.dumps(payload, sort_keys=True, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return file_hash(path)


def prepare_version(artifact, source, out):
    result = json.loads((artifact / "manifest.json").read_bytes())
    country = result["country"]
    original = Path(catalog.catalog_file(source, country))
    current = artifact / result["catalog"]["name"]
    if file_hash(original) != result["input_catalog_sha256"] or file_hash(current) != result["catalog"]["sha256"]:
        raise ValueError("catalog version inputs do not match the rebuild manifest")
    out.mkdir()
    target = Path(catalog.catalog_file(out, country))
    target.parent.mkdir()
    shutil.copyfile(current, target)
    with duckdb.connect(config={"threads": 1, "memory_limit": "2GB"}) as con:
        con.execute("""
            CREATE TEMP TABLE source_pool AS FROM read_parquet(?)
        """, (str(source / "pool.parquet"),))
        con.execute("CREATE TEMP TABLE full_catalog AS FROM read_parquet(?)", (str(current),))
        con.execute("""
            COPY (SELECT * FROM source_pool UNION ALL BY NAME
                   SELECT c.source_ref,split_part(c.source_ref,':',1) AS source,
                          substr(c.source_ref,strpos(c.source_ref,':')+1) AS source_id,c.name_key,
                          c.latitude AS lat,c.longitude AS lon,
                          CASE WHEN c.fsq_place_id IS NULL THEN []::VARCHAR[] ELSE [c.fsq_place_id] END AS fsq_ids,
                          true AS in_pool,'db_inventory' AS pool_basis,c.category AS pool_category,
                          c.name,[struct_pack(value := c.name,lang := 'und',kind := 'primary')] AS names,
                          c.country,[]::VARCHAR[] AS phones,c.wikidata_id AS wd_qid,
                          false AS large_feature,false AS container,0 AS info_rank
                   FROM full_catalog c ANTI JOIN source_pool p USING (source_ref))
            TO ? (FORMAT PARQUET)
        """, (str(out / "pool.parquet"),))
        catalog._changes(con, str(target), str(original), str(out / "changes.parquet"))
    source_manifest = json.loads((source / "manifest.json").read_bytes())
    source_manifest["core_publish"] = {"source_version": source.resolve().name, "catalog_sha256": file_hash(target)}
    source_manifest["version"] = out.name
    write(out / "manifest.json", source_manifest)


def publish(artifact, pin, bundle, out, applied=None):
    result = json.loads((artifact / "manifest.json").read_bytes())
    if result["mode"] != "report" or result["updated"] or result["removed"]:
        raise ValueError("the AWS report accepts only a read-only plan")
    if file_hash(artifact / result["catalog"]["name"]) != result["catalog"]["sha256"]:
        raise ValueError("the core plan output is incomplete")
    spec = json.loads(pin.read_bytes())
    country = result["country"]
    pinned_sha = spec["files"][f"catalog/{country.lower()}.parquet"]["sha256"]
    if spec["country"] != country or pinned_sha not in {result["input_catalog_sha256"], result["catalog"]["sha256"]}:
        raise ValueError("the plan and the pinned catalog are from different versions")
    if applied is not None:
        actual = json.loads((applied / "manifest.json").read_bytes())
        required = ("country", "target", "policy_sha256", "input_catalog_sha256", "selected", "catalog", "selection")
        if (actual["mode"] != "isolated" or any(actual[k] != result[k] for k in required)
                or actual.get("selection_logic_sha256") != result.get("selection_logic_sha256")):
            raise ValueError("read-only plan and isolated rebuild differ")
        if file_hash(applied / actual["catalog"]["name"]) != actual["catalog"]["sha256"]:
            raise ValueError("the isolated catalog file does not match its manifest")
        if file_hash(applied / actual["selection"]["name"]) != actual["selection"]["sha256"]:
            raise ValueError("the isolated selection file does not match its manifest")
    with tarfile.open(bundle, "r:") as tar:
        first = tar.next()
        if first is None or first.name != "pin.json" or not first.isfile() or first.size != pin.stat().st_size:
            raise ValueError("the catalog bundle has a different pin")
        with tar.extractfile(first) as file:
            if file.read() != pin.read_bytes():
                raise ValueError("the catalog bundle has a different pin")
    identity = {"format": 1, "country": country, "catalog_version": spec["catalog_version"],
                "pin_sha256": file_hash(pin)}
    if out.exists():
        raise FileExistsError(out)
    with tempfile.TemporaryDirectory(dir=out.parent) as temp:
        version = Path(temp) / "policy"
        version.mkdir()
        plan = write(version / "core-plan.json", {
            **identity, "mode": "report", "planned_active": result["selected"], "country_target": result["target"],
            "valid_outside_core": result["valid_tail"], "policy_sha256": result["policy_sha256"],
            "selection_logic_sha256": result.get("selection_logic_sha256"),
            "result_catalog_sha256": result["catalog"]["sha256"],
            "selection_sha256": result.get("selection", {}).get("sha256"),
        })
        validation = write(version / "validation.json", {
            **identity, "plan_sha256": plan, "status": "PASS", "db_writes": 0, "provider_calls": 0,
            "scope": "read_only_plan_and_catalog_integrity",
            "matches_isolated_rebuild": applied is not None,
        })
        digest = write(version / "policy-manifest.json", {
            **identity, "bundle_sha256": file_hash(bundle),
            "files": {"core-plan.json": plan, "validation.json": validation},
        })
        version.rename(out)
    return digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for field in ("artifact", "pin", "bundle", "out", "applied", "prepare-source"):
        parser.add_argument("--" + field, type=Path, required=field in ("artifact", "out"))
    args = parser.parse_args()
    if args.prepare_source:
        prepare_version(args.artifact, args.prepare_source, args.out)
        print(args.out)
    else:
        if args.pin is None or args.bundle is None:
            parser.error("--pin and --bundle are required")
        print(publish(args.artifact, args.pin, args.bundle, args.out, args.applied))


if __name__ == "__main__":
    main()
