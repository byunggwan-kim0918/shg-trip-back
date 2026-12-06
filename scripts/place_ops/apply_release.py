"""운영 쓰기 전용. 생산자의 선별 계획과 잠금 아래 다시 계산한 결과가 같아야 반영한다."""

from pathlib import Path
import shutil
import tempfile

import re

from report_worker import SHA, require, report_bundle

# Java 배치 및 즉시 보강과 같은 PostgreSQL 잠금.
PAID_LOCK = 0x5348475F42415443


def version_key(country, sha):
    require(re.fullmatch("[A-Z]{2}", country) and re.fullmatch(SHA, sha))
    return f"catalog/releases/{country}/{sha}/{country.lower()}.parquet"


def stage_catalog(client, bucket, spec, local):
    from base64 import b64encode
    from botocore.exceptions import ClientError

    sha = spec["catalog"]
    require(report_bundle.checksum(local) == sha)
    key = version_key(spec["country"], sha)
    try:
        with local.open("rb") as stream:
            result = client.put_object(
                Bucket=bucket,
                Key=key,
                Body=stream,
                IfNoneMatch="*",
                ChecksumSHA256=b64encode(bytes.fromhex(sha)).decode(),
            )
    except ClientError as exc:
        if exc.response.get("ResponseMetadata", {}).get("HTTPStatusCode") != 412:
            raise
        result = client.head_object(Bucket=bucket, Key=key)
    version = result.get("VersionId")
    require(version not in (None, "", "null"))
    with tempfile.TemporaryDirectory() as tmp:
        check = Path(tmp) / "checked.parquet"
        obj = client.get_object(Bucket=bucket, Key=key, VersionId=version)
        with check.open("xb") as file, obj["Body"] as body:
            shutil.copyfileobj(body, file)
        require(report_bundle.checksum(check) == sha)
    return version


def digest_records(records):
    from report_worker import digest, encode

    return digest(encode(records))


def enrichment_signature(conn, country):
    return conn.execute(
        """
        SELECT count(enriched_at), count(embedding), md5(string_agg(
            md5(jsonb_build_array(id,enriched_at,enrich_input_fp,embedding_text_fp,embedding::text)::text),
            '' ORDER BY id))
        FROM places WHERE country=%s
        """,
        (country,),
    ).fetchone()


def apply_release(conn, spec, version):
    import pipeline.core_rebuild as core
    from psycopg import sql

    code, generation, sha = spec["country"], spec["generation"], spec["catalog"]
    version_key(code, sha)
    require(version not in (None, "", "null"))
    require(core.file_hash(core.TARGETS) == spec["policy"])
    require(core.file_hash(Path(core.__file__)) == spec.get("selection_logic_sha256"))
    params = {"country": code, "target": core.target_for(code), "trusted": list(core.TRUSTED)}
    with tempfile.TemporaryDirectory() as scratch, conn.transaction():
        conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        conn.execute("SET LOCAL statement_timeout='180s'")
        conn.execute("SET LOCAL lock_timeout='5s'")
        require(conn.execute("SELECT pg_try_advisory_xact_lock(%s::bigint)", (PAID_LOCK,)).fetchone()[0])
        require(
            conn.execute(
                "SELECT pg_try_advisory_xact_lock(hashtext(%s))", (f"place-cycle:{code}",)
            ).fetchone()[0]
        )
        conn.execute("LOCK TABLE places IN SHARE ROW EXCLUSIVE MODE")
        # 새 쓰기 작업은 drain 증거를 먼저 확보해야 한다. 애매한 공급자 호출은 보존한다.
        require(
            not conn.execute(
                """
            SELECT EXISTS (SELECT 1 FROM place_enrich_requests r JOIN places p ON p.id=r.place_id
               WHERE p.country=%s AND (r.claimed_until>now() OR r.provider_stage IS NOT NULL))
            """,
                (code,),
            ).fetchone()[0]
        )
        current = conn.execute(
            "SELECT generation,sha256,object_version FROM place_catalog_releases WHERE country=%s FOR UPDATE",
            (code,),
        ).fetchone()
        if current == (generation, sha, version):
            return {"changed": 0, "current": sha, "status": "UNCHANGED"}
        require((list(current) if current else None) == spec["previous_pin"])
        require(not current or generation > current[0])
        refs = core.user_ref_counts(conn)
        require(digest_records(refs) == spec["references"])
        plan = core.plan_query(conn)
        conn.execute(sql.SQL("CREATE TEMP TABLE core_plan ON COMMIT DROP AS ") + plan, params)
        plan = sql.SQL("SELECT * FROM core_plan")
        selection = Path(scratch) / "selection.csv"
        core.export_selection(conn, plan, params, selection)
        require(core.file_hash(selection) == spec["selection"])
        expected = core.summarize(conn, plan, params)
        require(expected["selected"] == spec["selected"])
        before_enrichment = enrichment_signature(conn, code)
        changed = core.apply_plan(conn, params)
        actual = core.inventory(conn, code)
        require(
            actual["active_representatives"] == expected["selected"] and core.user_ref_counts(conn) == refs
        )
        require(enrichment_signature(conn, code) == before_enrichment)
        # 경쟁 승격 노출을 막기 위해 앱 drain 상태에서 데이터와 판을 같은 트랜잭션에 반영한다.
        conn.execute(
            """
            INSERT INTO place_catalog_releases(country,generation,sha256,object_version)
            VALUES (%s,%s,%s,%s)
            ON CONFLICT(country) DO UPDATE SET generation=excluded.generation,sha256=excluded.sha256,
                object_version=excluded.object_version,changed_at=now()
            """,
            (code, generation, sha, version),
        )
    return {"changed": changed, "current": sha, "status": "APPLIED"}
