"""고정 카탈로그와 함께 제출된 읽기 전용 계획의 출처와 검증 결과를 확인한다."""
import hashlib
import json
from pathlib import Path
import re

from .sync_report import InvalidReport


SCOPE = "read_only_plan_and_catalog_integrity"


def _load(path, expected):
    raw = Path(path).read_bytes()
    if hashlib.sha256(raw).hexdigest() != expected:
        raise InvalidReport("정책 산출물 해시 불일치")
    value = json.loads(raw)
    if not isinstance(value, dict):
        raise InvalidReport("정책 산출물 형식 오류")
    return value


def verify(root, digest, country, bundle_sha, pin):
    root = Path(root)
    manifest = _load(root / "policy-manifest.json", digest)
    pin_bytes = pin.read_bytes()
    spec = json.loads(pin_bytes)
    identity = {"country": country, "catalog_version": spec["catalog_version"],
                "pin_sha256": hashlib.sha256(pin_bytes).hexdigest()}
    if spec["country"] != country or manifest.get("bundle_sha256") != bundle_sha:
        raise InvalidReport("카탈로그 묶음 불일치")
    files = manifest.get("files")
    if not isinstance(files, dict) or set(files) != {"core-plan.json", "validation.json"}:
        raise InvalidReport("정책 파일 목록 오류")
    plan = _load(root / "core-plan.json", files["core-plan.json"])
    validation = _load(root / "validation.json", files["validation.json"])
    for item in (manifest, plan, validation):
        if type(item.get("format")) is not int or item["format"] != 1 or any(
                item.get(k) != v for k, v in identity.items()):
            raise InvalidReport("정책 국가·판·입력 불일치")
    count = plan.get("planned_active")
    if plan.get("mode") != "report" or type(count) is not int or count < 0:
        raise InvalidReport("읽기 전용 계획 필요")
    if validation.get("plan_sha256") != files["core-plan.json"] or validation.get("status") != "PASS":
        raise InvalidReport("계획 검증 미통과")
    if validation.get("scope") != SCOPE:
        raise InvalidReport("읽기 전용 계획·카탈로그 검증 범위가 필요합니다")
    for key in ("db_writes", "provider_calls"):
        if type(validation.get(key)) is not int or validation[key] != 0:
            raise InvalidReport("읽기 전용 검증 기록 필요")
    # 행과 자유 서술은 로그·보고서에 복사하지 않는다. 국가별 평균 목표는 상한이 아니다.
    evidence = {**identity, "manifest_sha256": digest, "bundle_sha256": bundle_sha,
                "files": files, "planned_active": count, "status": "PASS"}
    # 구형 계약은 기존 읽기 전용 보고에 사용한다. 적용 가능한 새 판은 선별 코드까지 묶는다.
    if plan.get("selection_logic_sha256") is not None:
        for key in ("selection_logic_sha256", "selection_sha256", "policy_sha256", "result_catalog_sha256"):
            value = plan.get(key)
            if not isinstance(value, str) or not re.fullmatch(r"[0-9a-f]{64}", value):
                raise InvalidReport("선별 코드 또는 산출물 해시 형식 오류")
            evidence[key] = value
    return evidence
