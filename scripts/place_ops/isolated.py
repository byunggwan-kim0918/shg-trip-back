"""로컬 시험 사본에만 접속한다. COPY 행과 DB 오류 원문을 로그에 남기지 않는다."""

import json
import os
from pathlib import Path
import re
import resource
import subprocess
import sys
import time
import uuid
from contextlib import contextmanager
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "place-pipeline"))
from pipeline import sync, sync_report, report_bundle


@contextmanager
def reader(database):
    if not re.fullmatch(r"trip_core_rebuild_full_[a-z]+(?:_final)?_[0-9]{8}", database):
        raise ValueError("격리 DB 필요")
    command = [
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
    ]
    with subprocess.Popen(
        command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL
    ) as proc:

        class Session:
            def execute(self, sql, output=None):
                marker = uuid.uuid4().hex.encode()
                proc.stdin.write(sql.strip().rstrip(";").encode() + b";\n\\echo " + marker + b"\n")
                proc.stdin.flush()
                lines = []
                for line in proc.stdout:
                    if line.rstrip(b"\r\n") == marker:
                        return lines
                    if output:
                        output.write(line)
                    else:
                        lines.append(line.decode().strip())
                raise RuntimeError("시험 DB 질의 실패")

        conn = Session()
        if conn.execute(
            "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY; SET LOCAL statement_timeout='60s'; "
            "SET LOCAL lock_timeout='2s'; SHOW transaction_read_only"
        ) != ["on"]:
            raise RuntimeError("읽기 전용 확인 실패")
        yield conn
        conn.execute("ROLLBACK")


def copy_out(conn, statement, path):
    with open(path, "xb") as output:
        conn.execute(statement.as_string(None), output)


def replay(code, database, bundle, digest, out, contract=None, *, job=None):
    if not re.fullmatch("[A-Z]{2}", code):
        raise ValueError("국가 코드 오류")
    started = time.monotonic()
    stats = {}

    @contextmanager
    def snapshot(con, country, scratch):
        with reader(database) as conn:
            if country != code or conn.execute(
                f"SELECT pg_try_advisory_lock(hashtext('place-cycle:{code}'))"
            ) != ["t"]:
                raise sync_report.Busy(code)
            tick = time.monotonic()
            with patch.object(sync, "_copy_out", copy_out):
                sync._load_db(conn, con, code, scratch, snapshot=True)
            files = sync_report._files(scratch, sync.DB_SNAPSHOT_FILES)
            stats.update(
                snapshot_s=time.monotonic() - tick, csv_bytes=sum(v["bytes"] for v in files.values())
            )
            for name in files:
                (scratch / name).unlink()
            conn.execute("COMMIT; SET default_transaction_read_only=on")
            tick = time.monotonic()
            yield files, conn
            stats["compare_publish_s"] = time.monotonic() - tick

    args = ["run", "--country", code, "--bundle", str(bundle), "--sha256", digest, "--out", str(out)]
    if contract:
        args += [
            "--policy-dir",
            str(contract / "policy"),
            "--policy-sha256",
            (contract / "policy.sha256").read_text().strip(),
        ]
    with patch.object(sync_report, "_snapshot", snapshot):
        result = job() if job else report_bundle.main(args)
    usage = resource.getrusage(resource.RUSAGE_SELF)
    print(
        json.dumps(
            dict(
                stats,
                country=code,
                elapsed=time.monotonic() - started,
                cpu=usage.ru_utime + usage.ru_stime,
                rss_native=usage.ru_maxrss,
                exit=result,
            )
        )
    )
    return result


if __name__ == "__main__":
    os.umask(0o077)
    code, database, source, out = sys.argv[1:]
    source = Path(source)
    contract = source if source.is_dir() else None
    bundle = source / "catalog.tar" if contract else source
    digest = (contract / "bundle.sha256").read_text().strip() if contract else os.environ["BUNDLE_SHA256"]
    sys.exit(replay(code, database, bundle, digest, Path(out), contract))
