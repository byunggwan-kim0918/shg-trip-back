"""생산자가 넘긴 파일과 시험 DB로 AWS 작업 경로를 확인한다. S3만 메모리로 대체한다."""

import json
import os
from pathlib import Path
import sys
from isolated import replay
import report_worker as worker


class Body:
    def __init__(self, path):
        self.path = path

    def read(self):
        return self.path.read_bytes()

    def iter_chunks(self, chunk_size):
        with self.path.open("rb") as f:
            while data := f.read(chunk_size):
                yield data


class Client:
    def __init__(self, root, spec, expected):
        self.root, self.spec, self.expected = root, spec, expected
        self.control = None
        self.artifacts = {}
        self.gets = 0

    def list_objects_v2(self, **kwargs):
        return {"Contents": [{"Key": kwargs["Prefix"]}]} if self.control else {}

    def get_object(self, Key, **kwargs):
        self.gets += 1
        if Key.endswith("/control.json"):
            from io import BytesIO

            return dict(Body=BytesIO(self.control), ETag=worker.digest(self.control))
        _, _, country, area, sha, name = Key.split("/")
        worker.require(country == self.spec["country"] and area == "inputs")
        bundle = name == "catalog.tar"
        worker.require(sha == self.spec["sha256" if bundle else "policy_sha256"])
        path = self.root / name if bundle else self.root / "policy" / name
        return dict(Body=Body(path), ContentLength=path.stat().st_size)

    def put_object(self, Key, Body, **kwargs):
        if Key.endswith("/control.json"):
            if self.control:
                worker.require(kwargs["IfMatch"] == worker.digest(self.control))
            else:
                worker.require(kwargs["IfNoneMatch"] == "*")
            self.control = Body
            return {"ETag": worker.digest(Body)}
        worker.require(kwargs["IfNoneMatch"] == "*")
        if not Key.endswith("/done"):
            name = Key.split("/")[-1]
            worker.require(Key.split("/")[-2] == self.expected.name)
            worker.require(worker.digest(Body.read()) == worker.report_bundle.checksum(self.expected / name))
            self.artifacts[name] = True
        return {"ETag": "local"}


def smoke(root, audit, expected, database):
    row = json.loads(audit.read_bytes())
    code = row["country"]
    worker.require(row["duplicate_excess"] == 0 and row["scope"] == "national_sources")
    spec = dict(
        country=code,
        generation=1,
        timeout=900,
        version_id="local",
        policy_version_id="local",
        sha256=(root / "bundle.sha256").read_text().strip(),
        policy_sha256=(root / "policy.sha256").read_text().strip(),
        rebuild=dict(
            selected=row["selected"],
            selection_sha256=row["selection"],
            policy_sha256=row["policy"],
            result_catalog_sha256=row["catalog"],
        ),
    )
    client = Client(root, spec, expected)
    store = worker.Store(client, "local", code)

    def job():
        worker.require(worker.run(store, spec) == 0 and len(client.artifacts) == 3)
        before = client.gets
        worker.require(worker.run(store, spec) == 0 and client.gets == before + 1)
        return 0

    return replay(code, database, root / "catalog.tar", spec["sha256"], expected, root, job=job)


if __name__ == "__main__":
    os.umask(0o077)
    sys.exit(smoke(*map(Path, sys.argv[1:4]), sys.argv[4]))
