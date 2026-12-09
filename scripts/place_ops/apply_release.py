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
        require(obj.get("VersionId") == version)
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
        require(version == spec["catalog_version"])
        lock_writers(conn, code)
        current = conn.execute(
            "SELECT generation,sha256,object_version FROM place_catalog_releases WHERE country=%s FOR UPDATE",
            (code,),
        ).fetchone()
        if current == (generation, sha, version):
            return {"changed": 0, "current": sha, "status": "UNCHANGED"}
        require((list(current) if current else None) == spec["previous_pin"])
        require(not current or not conn.execute("""
            SELECT to_jsonb(r)->'physical_receipt' IS DISTINCT FROM 'null'::jsonb
                   AND to_jsonb(r) ? 'physical_receipt'
            FROM place_catalog_releases r WHERE country=%s
        """, (code,)).fetchone()[0])
        require(not current or generation > current[0])
        require(country_baseline(conn, code) == spec["baseline"])
        refs = core.user_ref_counts(conn)
        require(digest_records(refs) == spec["references"])
        plan = core.plan_query(conn)
        conn.execute(sql.SQL("CREATE TEMP TABLE core_plan ON COMMIT DROP AS ") + plan, params)
        plan = sql.SQL("SELECT * FROM core_plan")
        selection = Path(scratch) / "selection.csv"
        core.export_selection(conn, plan, params, selection)
        require(core.file_hash(selection) == spec["selection"])
        require(membership(selection, code, parquet=False) == spec["membership"])
        expected = core.summarize(conn, plan, params)
        require(expected["selected"] == spec["selected"])
        before_enrichment = enrichment_signature(conn, code)
        check_undo(conn, spec)
        changed = core.apply_plan(conn, params)
        require(changed == spec["changed"])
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


def export_undo(conn, code, target, plan=None, params=None):
    """승인용 core_plan에서 변경할 행의 이전 값만 추출한다. 사용자 원문은 포함하지 않는다."""
    conn.execute("SET LOCAL TIME ZONE 'UTC'")
    from psycopg import sql
    source = sql.SQL("SELECT * FROM core_plan") if plan is None else plan
    with conn.cursor().copy(sql.SQL("""
        COPY (SELECT p.id,p.active,p.deactivated_at,p.deactivated_reason,r.selected,
                     CASE WHEN r.selected THEN NULL WHEN r.valid THEN 'catalog' ELSE 'policy' END
              FROM places p JOIN ({source}) r ON r.id=p.id
              WHERE p.country=%(country)s AND (p.active IS DISTINCT FROM r.selected OR
                (NOT r.selected AND NOT r.valid AND p.deactivated_reason='catalog'))
              ORDER BY p.id) TO STDOUT (FORMAT CSV)
        """).format(source=source), params or {"country": code}) as rows:
        for block in rows:
            target.write(block)


def check_undo(conn, spec):
    import hashlib
    with tempfile.TemporaryFile() as f:
        export_undo(conn, spec["country"], f)
        f.seek(0)
        require(hashlib.file_digest(f, "sha256").hexdigest() == spec["backup"])


def lock_writers(conn, code, *, read_committed=False):
    isolation = "READ COMMITTED" if read_committed else "REPEATABLE READ"
    conn.execute("SET TRANSACTION ISOLATION LEVEL " + isolation)
    conn.execute("SET LOCAL statement_timeout='180s'")
    conn.execute("SET LOCAL lock_timeout='5s'")
    conn.execute("LOCK TABLE places IN SHARE ROW EXCLUSIVE MODE")
    require(conn.execute("SELECT pg_try_advisory_xact_lock(%s::bigint)", (PAID_LOCK,)).fetchone()[0])
    require(conn.execute("SELECT pg_try_advisory_xact_lock(hashtext(%s))", (f"place-cycle:{code}",)).fetchone()[0])
    require_idle_queue(conn, code)


def require_idle_queue(conn, code):
    require(not conn.execute("""
        SELECT EXISTS (SELECT 1 FROM place_enrich_requests r JOIN places p ON p.id=r.place_id
        WHERE p.country=%s AND (r.claimed_until>now() OR r.provider_stage IS NOT NULL))
        """, (code,)).fetchone()[0])


def restore_release(conn, spec, raw):
    """신규판과 동일 트랜잭션이 기록한 행만 원복한다. 이후 변경이 하나라도 있으면 전부 취소한다."""
    from report_worker import digest
    from pipeline import core_rebuild as core

    require(digest(raw) == spec["backup"])
    code, old = spec["country"], spec["previous_pin"]
    version_key(code, spec["catalog"])
    if old is not None:
        require(old[1] == spec["previous"] and old[0] < spec["generation"] and old[2] not in ("", "null", None))
    with conn.transaction():
        lock_writers(conn, code)
        current = conn.execute("""
            SELECT generation,sha256,object_version FROM place_catalog_releases WHERE country=%s FOR UPDATE
            """, (code,)).fetchone()
        require(current == (spec["generation"], spec["catalog"], spec["catalog_version"]))
        before = core.user_ref_counts(conn)
        conn.execute("""CREATE TEMP TABLE restore_rows ON COMMIT DROP AS
            SELECT id,active,deactivated_at,deactivated_reason,active AS selected,deactivated_reason AS reason
            FROM places WITH NO DATA""")
        conn.execute("ALTER TABLE restore_rows ADD PRIMARY KEY (id)")
        with conn.cursor().copy("COPY restore_rows FROM STDIN (FORMAT CSV)") as rows:
            rows.write(raw)
        count = conn.execute("SELECT count(*) FROM restore_rows").fetchone()[0]
        require(count == spec["changed"])
        changed = conn.execute("""
            UPDATE places p SET active=u.active, deactivated_at=u.deactivated_at,
                deactivated_reason=u.deactivated_reason
            FROM restore_rows u, place_catalog_releases r
            WHERE p.id=u.id AND r.country=%s AND p.country=r.country AND p.xmin=r.xmin
              AND p.active=u.selected AND p.deactivated_reason IS NOT DISTINCT FROM u.reason
            """, (code,)).rowcount
        require(changed == count)
        if old is None:
            conn.execute("DELETE FROM place_catalog_releases WHERE country=%s", (code,))
        else:
            conn.execute("""UPDATE place_catalog_releases SET generation=%s,sha256=%s,
                         object_version=%s,changed_at=now() WHERE country=%s""", (*old, code))
        require(before == core.user_ref_counts(conn))
    return changed


def country_baseline(conn, code):
    """국가 내 장소 및 사진·원천 연결의 행 버전 변경을 감지한다. DB 외부로 행을 내보내지 않는다."""
    import hashlib
    result = hashlib.sha256()
    for query in (
        "SELECT id,xmin FROM places WHERE country=%s ORDER BY id",
        """SELECT i.id,i.xmin FROM place_images i JOIN places p ON p.id=i.place_id
           WHERE p.country=%s ORDER BY i.id""",
        """SELECT s.place_id,s.xmin,md5(s.source||':'||s.source_record_id)
           FROM place_source_refs s JOIN places p ON p.id=s.place_id
           WHERE p.country=%s ORDER BY s.source,s.source_record_id""",
    ):
        result.update(b"\0")
        with conn.cursor().copy("COPY (" + query + ") TO STDOUT (FORMAT CSV)", (code,)) as rows:
            for block in rows:
                result.update(block)
    return result.hexdigest()


def prepare_cutover(conn, code, folder):
    """승인 전 사설 읽기 전용 실행용. 전환 자료는 별도 보안 공간에만 보관한다."""
    from pipeline import core_rebuild as core

    require(re.fullmatch("[A-Z]{2}", code))
    params = dict(country=code, target=core.target_for(code), trusted=list(core.TRUSTED))
    folder.mkdir(mode=0o700, exist_ok=False)
    with conn.transaction():
        conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
        core.configure_transaction(conn, False)
        plan = core.plan_query(conn)
        selection = folder / "selection.csv"
        core.export_selection(conn, plan, params, selection)
        previous = conn.execute("""
            SELECT generation,sha256,object_version FROM place_catalog_releases WHERE country=%s
        """, (code,)).fetchone()
        refs = core.user_ref_counts(conn)
        baseline = country_baseline(conn, code)
        undo = folder / "undo.csv"
        with undo.open("xb") as out:
            export_undo(conn, code, out, plan, params)
        import csv
        with undo.open(newline="") as f:
            changed = activated = deactivated = 0
            for _, active, _, _, selected, _ in csv.reader(f):
                changed += 1
                activated += active == "f" and selected == "t"
                deactivated += active == "t" and selected == "f"
        with selection.open(newline="") as f:
            selected_count = sum(row["selected"] == "t" for row in csv.DictReader(f))
        total = conn.execute("SELECT count(*) FROM places WHERE country=%s", (code,)).fetchone()[0]
        return dict(country=code, membership=membership(selection, code, parquet=False),
                    previous_pin=list(previous) if previous else None,
                    references=digest_records(refs), baseline=baseline, selected=selected_count,
                    inserted=0, changed=changed, activated=activated, deactivated=deactivated,
                    reason_only=changed-activated-deactivated, unchanged=total-changed,
                    backup=core.file_hash(undo), selection=core.file_hash(selection),
                    policy=core.file_hash(core.TARGETS), selection_logic_sha256=core.file_hash(Path(core.__file__)))


def membership(path, code, *, parquet):
    """전체판과 선별 CSV의 유효 ID와 활성 구분을 순서와 무관하게 비교한다."""
    import duckdb
    import hashlib
    require(re.fullmatch("[A-Z]{2}", code))
    with duckdb.connect(config={"threads": 1, "memory_limit": "384MB"}) as db:
        if parquet:
            require(db.execute("""
                SELECT count(*) FROM read_parquet(?) WHERE country IS DISTINCT FROM ?
                    OR (archive_place_id IS NOT NULL AND in_postgres_core IS NULL)
                    OR (archive_place_id IS NULL AND in_postgres_core IS TRUE)
                """, [str(path), code]).fetchone()[0] == 0)
            query = """SELECT archive_place_id::BIGINT,in_postgres_core FROM read_parquet(?)
                       WHERE archive_place_id IS NOT NULL ORDER BY 1"""
        else:
            query = """SELECT id::BIGINT,selected::BOOLEAN FROM read_csv(?,header=true,all_varchar=true)
                       WHERE valid::BOOLEAN ORDER BY 1"""
        h = hashlib.sha256(code.encode())
        cursor = db.execute(query, [str(path)])
        last = 0
        while rows := cursor.fetchmany(4096):
            for place_id, selected in rows:
                require(place_id > last and type(selected) is bool)
                last = place_id
                h.update(place_id.to_bytes(8, "big") + bytes([selected]))
        require(last > 0)
        return h.hexdigest()
