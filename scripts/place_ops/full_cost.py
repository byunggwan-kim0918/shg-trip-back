"""장소 자동화 증분 비용 시나리오. 각 가정은 운영 실측으로 교체한다."""
from argparse import ArgumentParser
from dataclasses import asdict, dataclass
import json

from estimate import estimate as report_cost


@dataclass(frozen=True)
class Workload:
    report: float
    checks: int
    probe_minutes: float
    builds: int
    build_hours: float
    apply_hours: float
    paid_hours: float
    retained_gb: float
    logs_gb: float
    extra_backup_gb: float
    backup_unit_price: float
    chargeable_network_gb: float
    transfer_unit_price: float
    legacy_collection_hours: float = 0
    external_usd: float = 0
    build_vcpus: int = 2


def estimate(w: Workload):
    source_rate = 2 * .03725 + 8 * .00409 + 20 * .000127
    task_rate = .03725 + 4 * .00409
    build_rate = w.build_vcpus * task_rate + 20 * .000127
    cost = {
        'report': w.report,
        'source_checks': w.checks * max(w.probe_minutes, 1) / 60 * source_rate,
        'catalog_build_and_core_plan': w.builds * w.build_hours * build_rate,
        'apply_and_verification': w.apply_hours * task_rate,
        'paid_stage_compute': w.paid_hours * task_rate,
        'source_and_release_workflow': (w.checks * 4 + w.builds * 30) * .000025,
        'derived_catalog_and_source_cache': w.retained_gb * .025,
        'backup_increment': w.extra_backup_gb * w.backup_unit_price,
        'network': w.chargeable_network_gb * w.transfer_unit_price,
        'observability': .20 + w.logs_gb * (.76 + .0314 * 14/30),
        'legacy_collection_compute': w.legacy_collection_hours * task_rate,
        'external_paid': w.external_usd,
    }
    return dict(assumptions=asdict(w),cost=cost,subtotal=sum(cost.values()))


def cutover_cost(*, build_hours, vcpus, task_hours, backup_gib=0, backup_days=7,
                 image_transfer_gb=0, charged_gb_rate=.01, logs_gb=.01,
                 request_reserve=.005, cleanup_reserve=.025):
    """한 국가의 일회성 증분 견적. 과금되는 추가 백업과 전송량만 지정한다."""
    if min(build_hours, vcpus, task_hours, backup_gib, backup_days, image_transfer_gb,
           charged_gb_rate, logs_gb, request_reserve, cleanup_reserve) < 0:
        raise ValueError("음수 비용 또는 자원")
    task = .03725 + 4 * .00409
    costs = dict(build=build_hours * (vcpus * task + 20 * .000127),
                 tasks=task_hours * task, backup=backup_gib * backup_days / 30 * .095,
                 transfer=image_transfer_gb * charged_gb_rate, logs=logs_gb * (.76 + .0314 * 14 / 30),
                 requests_and_transitions=request_reserve, failure_and_cleanup=cleanup_reserve)
    return dict(costs=costs, subtotal=sum(costs.values()))


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--jp-report-seconds", type=float)
    parser.add_argument("--jp-report-bytes", type=int)
    args = parser.parse_args()
    japan_report = .170
    if args.jp_report_seconds is not None and args.jp_report_bytes is not None:
        japan_report = report_cost(args.jp_report_bytes, args.jp_report_seconds, 30, 4)["subtotal"]

    for code, report, storage, build in [("KR", .155, 8, .5), ("JP", japan_report, 14, 1)]:
        for label, network, backup, frequency in [("low", 0, 0, 4), ("upper_scenario", 20, 10, 8)]:
            measured_seconds = 4031 if code == "KR" else 141
            runs = 4 if label == "low" else 30
            vcpus = 4 if code == "JP" and label == "upper_scenario" else 2
            workload = Workload(
                report, 30, 2, frequency, build, .5, 2, storage, .05, backup, .1, network, .01,
                legacy_collection_hours=runs * measured_seconds / 3600,
                build_vcpus=vcpus,
            )
            print(json.dumps(dict(country=code, scenario=label, **estimate(workload))))
