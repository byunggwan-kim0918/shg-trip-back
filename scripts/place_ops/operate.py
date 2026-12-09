"""운영자가 나라별 장소 교체를 실행한다. 표준 라이브러리와 AWS CLI만 쓴다.

abort    DB에 반영되지 않고 실패한 apply·rollback을 다시 실행할 수 있게 푼다(run abort).
image    ./gradlew bootJar 결과로 작업 이미지를 빌드해 올린다.
stage    승인한 선정 매니페스트·카탈로그·선정 CSV를 S3에 고정하고 prepare 요청 파일을 만든다.
run      일회성 ECS 태스크로 prepare·apply·publish·tidy·confirm·rollback 한 단계를 실행한다.
attest   서비스에서 확인한 항목을 기록한다. confirm과 rollback 마감에 쓴다.
"""

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

CLUSTER = "shgtrip-cluster"
TASK = "shgtrip-place-release"
APP_SERVICE = "shgtrip-app"
LOG_GROUP = "/ecs/shgtrip/batch"
REPOSITORY = "shgtrip-place-release"
ROOT = Path(__file__).resolve().parents[2]
STAGES = ("prepare", "apply", "publish", "tidy", "confirm", "rollback", "reconcile", "abort")
CHECKS = ("consumer", "search", "promotion", "itinerary")


def encode(value):
    # report_worker.encode와 같은 형식이어야 승인 해시가 맞는다.
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True).encode()


def sha256(path):
    # 기본 python3가 3.9인 기기에서도 돈다.
    digest = hashlib.sha256()
    with Path(path).open("rb") as file:
        while block := file.read(1024 * 1024):
            digest.update(block)
    return digest.hexdigest()


def aws(*args, text=False):
    command = ["aws", *args, "--output", "text" if text else "json"]
    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode != 0:
        raise SystemExit(f"aws {args[0]} {args[1]} 실패: {result.stderr.strip()}")
    output = result.stdout.strip()
    return output if text else json.loads(output or "null")


def bucket_name():
    return "shgtrip-data-" + aws("sts", "get-caller-identity", "--query", "Account", text=True)


def put(bucket, key, path):
    version = aws("s3api", "put-object", "--bucket", bucket, "--key", key, "--body", str(path),
                  "--query", "VersionId", text=True)
    if version in ("", "None", "null"):
        raise SystemExit(f"버전 없는 업로드: {key}")
    return version


def build_context(folder, jar):
    # 저장소의 .dockerignore는 앱 이미지용이라 작업 이미지에 필요한 파일만 따로 모은다.
    for name in ("place-pipeline/pipeline", "place-pipeline/countries"):
        shutil.copytree(ROOT / name, folder / name, ignore=shutil.ignore_patterns("__pycache__"))
    (folder / "scripts/pilot").mkdir(parents=True)
    shutil.copy(ROOT / "scripts/pilot/report_job.py", folder / "scripts/pilot")
    shutil.copytree(ROOT / "scripts/place_ops", folder / "scripts/place_ops",
                    ignore=shutil.ignore_patterns("__pycache__"))
    shutil.copy(jar, folder / "shg-app.jar")


def image(args):
    def git(*command):
        return subprocess.run(["git", "-C", str(ROOT), *command], check=True, capture_output=True,
                              text=True).stdout.strip()

    # rollback은 spec에 고정한 실행 코드를 요구하므로 어느 커밋의 이미지인지 남긴다.
    if git("status", "--porcelain"):
        raise SystemExit("커밋하지 않은 변경이 있으면 이미지를 올리지 않습니다")
    commit = git("rev-parse", "--short=12", "HEAD")
    account = aws("sts", "get-caller-identity", "--query", "Account", text=True)
    registry = f"{account}.dkr.ecr.ap-northeast-2.amazonaws.com"
    password = aws("ecr", "get-login-password", text=True)
    subprocess.run(["docker", "login", "--username", "AWS", "--password-stdin", registry],
                   input=password, text=True, check=True, capture_output=True)
    tags = [f"{registry}/{REPOSITORY}:{tag}" for tag in ("current", "git-" + commit)]
    with tempfile.TemporaryDirectory() as work:
        build_context(Path(work), args.jar)
        subprocess.run(["docker", "build", "--platform", "linux/arm64", "--provenance=false",
                        "-f", str(Path(work) / "scripts/place_ops/release.Dockerfile"),
                        "-t", tags[0], "-t", tags[1], work], check=True)
    for tag in tags:
        subprocess.run(["docker", "push", tag], check=True)
    print(f"이미지 커밋 {commit}")


def stage(args):
    manifest = json.loads(args.manifest.read_bytes())
    code = manifest["country"]
    for name, path in (("catalog", args.catalog), ("selection", args.selection)):
        if sha256(path) != manifest[name]:
            raise SystemExit(f"{name} 파일이 매니페스트의 해시와 다릅니다")
    bucket = bucket_name()
    prefix = f"phase6/release/{code}/"
    report = sha256(args.manifest)
    request = dict(
        country=code, generation=args.generation, report=report,
        report_version=put(bucket, f"{prefix}selection/{report}.json", args.manifest),
        catalog_version=put(bucket, f"catalog/releases/{code}/{manifest['catalog']}/{code.lower()}.parquet",
                            args.catalog),
        selection_version=put(bucket, f"{prefix}selection/{manifest['selection']}.csv", args.selection),
        # 운영자가 이 값으로 전환 조건을 확인했다고 승인한다.
        owner="aws", legacy_drained=True, new_orphans=0, duplicate_excess=0, quality_pass=True,
    )
    args.out.write_bytes(encode(request))
    print(f"요청 파일: {args.out}")


def network(cluster):
    config = aws("ecs", "describe-services", "--cluster", cluster, "--services", APP_SERVICE,
                 "--query", "services[0].networkConfiguration")
    return json.dumps(config)


def overrides(stage_name, spec_raw, timeout):
    spec = json.loads(spec_raw)
    grant = dict(stage=stage_name, country=spec["country"], release=hashlib.sha256(spec_raw).hexdigest())
    environment = dict(PLACE_RELEASE_STAGE=stage_name, PLACE_RELEASE_SPEC=spec_raw.decode(),
                       PLACE_RELEASE_GRANT=encode(grant).decode(), PLACE_RELEASE_TIMEOUT=str(timeout))
    return json.dumps({"containerOverrides": [{
        "name": "release", "environment": [{"name": k, "value": v} for k, v in environment.items()],
    }]})


def log_lines(task_id):
    """컨테이너가 시작하지 못하면 로그 스트림이 없고, 끝난 직후에는 늦게 보일 수 있다."""
    command = ["aws", "logs", "get-log-events", "--log-group-name", LOG_GROUP, "--log-stream-name",
               f"place-release/release/{task_id}", "--start-from-head", "--output", "json"]
    for _ in range(5):
        result = subprocess.run(command, capture_output=True, text=True)
        if result.returncode == 0 and (events := json.loads(result.stdout)["events"]):
            return [event["message"] for event in events]
        time.sleep(3)
    return []


def run(args):
    spec_raw = encode(json.loads(args.spec.read_bytes()))
    started = aws("ecs", "run-task", "--cluster", CLUSTER, "--task-definition", TASK, "--launch-type", "FARGATE",
                  "--network-configuration", network(CLUSTER),
                  "--overrides", overrides(args.stage, spec_raw, args.timeout))
    if started["failures"]:
        raise SystemExit(f"태스크를 시작하지 못했습니다: {started['failures']}")
    arn = started["tasks"][0]["taskArn"]
    task_id = arn.rsplit("/", 1)[1]
    print(f"{args.stage} 태스크 {task_id}", flush=True)
    while True:
        # 대기 명령은 10분에서 끝나므로 끝날 때까지 다시 기다린다.
        subprocess.run(["aws", "ecs", "wait", "tasks-stopped", "--cluster", CLUSTER, "--tasks", arn], check=False)
        task = aws("ecs", "describe-tasks", "--cluster", CLUSTER, "--tasks", arn)["tasks"][0]
        if task["lastStatus"] == "STOPPED":
            break
    exit_code = task["containers"][0].get("exitCode")
    print(f"exit={exit_code} {task.get('stoppedReason', '')}", flush=True)
    lines = log_lines(task_id)
    print("\n".join(lines))
    if exit_code != 0:
        raise SystemExit(f"{args.stage} 실패")
    if args.stage == "prepare":
        if not lines:
            raise SystemExit("prepare 로그를 읽지 못했습니다. CloudWatch에서 release 해시를 확인하세요")
        result = json.loads(lines[-1])
        code = result["country"]
        aws("s3api", "get-object", "--bucket", bucket_name(),
            "--key", f"phase6/release/{code}/spec/{result['release']}.json", str(args.out))
        print(f"spec 파일: {args.out}")


def attest(args):
    verified = set(args.verified.split(","))
    if verified != set(CHECKS):
        raise SystemExit(f"확인한 항목을 모두 적어야 합니다: {','.join(CHECKS)}")
    spec_raw = encode(json.loads(args.spec.read_bytes()))
    spec = json.loads(spec_raw)
    release = hashlib.sha256(spec_raw).hexdigest()
    receipt = dict({name: True for name in CHECKS}, release=release, catalog=spec["catalog"],
                   object_version=spec["catalog_version"], generation=spec["generation"])
    key = f"phase6/release/{spec['country']}/attestation/{release}.json"
    if args.rollback:
        receipt.update(catalog=spec["previous"], pin=spec["previous_pin"])
        key = f"phase6/release/{spec['country']}/attestation/{release}-rollback.json"
    path = args.spec.with_suffix(".attestation.json")
    path.write_bytes(encode(receipt))
    put(bucket_name(), key, path)
    print(f"기록: {key}")


def parse(argv):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    building = commands.add_parser("image")
    building.add_argument("--jar", type=Path, required=True)
    building.set_defaults(action=image)
    staging = commands.add_parser("stage")
    for name in ("manifest", "catalog", "selection"):
        staging.add_argument("--" + name, type=Path, required=True)
    staging.add_argument("--generation", type=int, required=True)
    staging.add_argument("--out", type=Path, required=True)
    staging.set_defaults(action=stage)
    running = commands.add_parser("run")
    running.add_argument("stage", choices=STAGES)
    running.add_argument("--spec", type=Path, required=True, help="prepare는 요청 파일, 그 뒤는 spec 파일")
    running.add_argument("--out", type=Path, help="prepare가 만든 spec을 받을 경로")
    running.add_argument("--timeout", type=int, default=3600)
    running.set_defaults(action=run)
    attesting = commands.add_parser("attest")
    attesting.add_argument("--spec", type=Path, required=True)
    attesting.add_argument("--verified", required=True, help=",".join(CHECKS))
    attesting.add_argument("--rollback", action="store_true")
    attesting.set_defaults(action=attest)
    args = parser.parse_args(argv)
    if args.command == "run" and args.stage == "prepare" and args.out is None:
        parser.error("prepare에는 --out이 필요합니다")
    return args


if __name__ == "__main__":
    arguments = parse(sys.argv[1:])
    arguments.action(arguments)
