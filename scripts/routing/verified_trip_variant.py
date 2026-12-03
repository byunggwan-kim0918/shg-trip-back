"""검토한 단일 GTFS 사본에서 해당 운행일에만 공식 종착 시각을 적용해 별도 그래프 입력을 만든다.

python3 verified_trip_variant.py SOURCE.zip VERIFIED.json OUT.zip
새 피드에는 원천 ID와 운행일을 다시 검토해야 한다. 운영 그래프 교체는 수행하지 않는다.
"""
import argparse
import csv
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import tempfile
import zipfile


def write_csv(out, fields, rows):
    buf = io.StringIO()
    writer = csv.DictWriter(buf, fieldnames=fields, lineterminator="\n")
    writer.writerows(rows)
    out.write(buf.getvalue().encode())


def variant(source, spec, target):
    with source.open("rb") as src:
        digest = hashlib.sha256()
        for chunk in iter(lambda: src.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != spec["feedSha256"]:
        raise ValueError("검토한 입력 피드와 해시가 다릅니다.")
    if target.exists():
        raise FileExistsError(target)
    trip, service = spec["tripId"], spec["serviceId"]
    replacement = trip + "-verified"
    dates = set(spec["dates"])
    matched = set()
    with tempfile.TemporaryDirectory(dir=target.parent) as tmp:
        candidate = Path(tmp) / "candidate.zip"
        with zipfile.ZipFile(source) as src, zipfile.ZipFile(candidate, "w", zipfile.ZIP_DEFLATED) as dst:
            if "calendar.txt" in src.namelist():
                raise ValueError("날짜별 calendar_dates 단독 피드에서만 적용할 수 있습니다.")
            for name in src.namelist():
                with src.open(name) as inp, dst.open(name, "w", force_zip64=True) as out:
                    if name not in {"trips.txt", "calendar_dates.txt", "stop_times.txt"}:
                        shutil.copyfileobj(inp, out)
                        continue
                    header = inp.readline()
                    fields = next(csv.reader([header.decode("utf-8-sig")]))
                    key = service if name == "calendar_dates.txt" else trip
                    prefix = (key + ",").encode()
                    out.write(header)
                    extra = []
                    for line in inp:
                        if not line.startswith(prefix):
                            out.write(line)
                            continue
                        row = dict(zip(fields, next(csv.reader([line.decode()]))))
                        if name == "calendar_dates.txt" and row["date"] in dates:
                            if row["exception_type"] != "1":
                                raise ValueError("원래 운행하지 않는 날입니다.")
                            matched.add(row["date"])
                            extra.append(dict(row, service_id=replacement))
                            continue
                        out.write(line)
                        if name == "trips.txt":
                            extra.append(dict(row, trip_id=replacement, service_id=replacement))
                        elif name == "stop_times.txt":
                            extra.append(dict(row, trip_id=replacement))
                    if name == "stop_times.txt":
                        last = max(extra, key=lambda r: int(r["stop_sequence"]))
                        if (last["stop_id"], last["arrival_time"], last["departure_time"]) != (
                                spec["stopId"], spec["oldTime"], spec["oldTime"]):
                            raise ValueError("종착 정류장 또는 정규 운행 시각이 다릅니다.")
                        last.update(arrival_time=spec["newTime"], departure_time=spec["newTime"])
                    write_csv(out, fields, extra)
        if matched != dates:
            raise ValueError("검토한 운행일 중 일부가 피드에 없습니다.")
        os.link(candidate, target)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("spec", type=Path)
    parser.add_argument("target", type=Path)
    args = parser.parse_args()
    variant(args.source, json.loads(args.spec.read_text()), args.target)
