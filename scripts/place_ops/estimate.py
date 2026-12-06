"""서울 리전 보고 시나리오. 수집·재구축·AI·기존 서비스 고정비는 별도로 더한다."""

import json
from pathlib import Path
import sys


def estimate(size, seconds, checks, changed, copies=2):
    if changed > checks or min(seconds, size, checks, changed, copies) < 0:
        raise ValueError("실행량 오류")
    hourly = 0.03725 + 4 * 0.00409
    storage = copies * size / 1e9 * 0.025
    compute = changed * max(60, seconds + 30) * hourly / 3600
    workflow = checks * 0.000001 + (checks * 4 + changed * 2) * 0.000025
    requests = (checks + changed * 7) * 0.0000045 + changed * 5 * 0.00000035
    logs = changed * 0.001 * (0.76 + 0.0314 * 14 / 30)
    costs = dict(
        storage=storage,
        compute=compute,
        workflow=workflow,
        requests=requests,
        logs=logs,
        alarms=0.10 if checks else 0,
    )
    return {**costs, "subtotal": sum(costs.values())}


if __name__ == "__main__":
    root = Path(sys.argv[1])
    data = {
        item["country"]: item for item in map(json.loads, (root / "audit.jsonl").read_text().splitlines())
    }
    data["KR"] = json.loads((root / "final.json").read_bytes())
    for code, item in data.items():
        if code in ("KR", "JP"):
            files = ["v3-2.log"] if code == "KR" else ["JP-1.log", "JP-2.log"]
            seconds = max(json.loads((root / file).read_text().splitlines()[1])["elapsed"] for file in files)
            if code == "KR":
                seconds = max(
                    seconds, json.loads((root / "smoke.log").read_text().splitlines()[-1])["elapsed"]
                )
            bundle = 411289600 if code == "KR" else 693841920
            for changed in [1, 4, 30]:
                print(
                    json.dumps(
                        dict(
                            country=code,
                            checks=30,
                            changed=changed,
                            local_seconds=seconds,
                            **estimate(item["bytes"] + bundle, seconds, 30, changed),
                        )
                    )
                )
        else:
            print(json.dumps(dict(country=code, checks=0, changed=0, **estimate(item["bytes"], 0, 0, 0))))
