"""도로 독립 실행과 OTP 추가 실행의 서울 리전 비용 가정."""
import argparse
from dataclasses import dataclass
import json
from math import ceil

from cost import GET, LOGS, fargate


@dataclass(frozen=True)
class Engine:
    cpu: float
    memory: float
    data_gb: float
    init_seconds: float
    generation_seconds: float
    edit_seconds: float
    maintenance: float

    def runs(self, trips, *, bandwidth, edits, retry, abandoned, transfer):
        generates = ceil(trips)
        edit_runs = ceil(trips * edits)
        abandoned_runs = ceil(trips * abandoned)
        retries = ceil((generates + edit_runs) * retry)
        starts = generates + edit_runs + abandoned_runs + retries
        # 이미지 준비 시간과 데이터 전송은 반복 실행마다 부담한다.
        cold = 15 + self.data_gb * 1000 / bandwidth + self.init_seconds
        pay = (
            (generates + retries) * fargate(self.cpu, self.memory, cold + self.generation_seconds)
            + edit_runs * fargate(self.cpu, self.memory, cold + self.edit_seconds)
            + abandoned_runs * fargate(self.cpu, self.memory, cold)
        )
        data_gb = self.data_gb * starts
        return pay + starts * (2 * GET + LOGS) + data_gb * transfer, data_gb, starts

    def fixed(self):
        # 두 데이터 판, 1 GB 이미지 보관 및 저빈도 검증 로그의 추정 단가.
        return self.maintenance + 2 * self.data_gb * .025 + .10 + .20


def estimate(count, road, transit, *, bandwidth=100, edits=.3, retry=0, abandoned=0, transfer=0, infra=0):
    options = dict(bandwidth=bandwidth, edits=edits, retry=retry, abandoned=abandoned, transfer=transfer)
    road_cost, road_gb, road_starts = road.runs(count * 94 / 96, **options)
    road_cost += road.fixed()
    transit_cost, transit_gb, transit_starts = 0, 0, 0
    for share, engine in transit:
        cost, gb, starts = engine.runs(count * share, **options)
        transit_cost += cost + engine.fixed()
        transit_gb += gb
        transit_starts += starts
    reserve = 2
    return dict(trips=count, road=road_cost, otp=transit_cost, infra=infra, reserve=reserve,
                total=road_cost + transit_cost + infra + reserve, starts=road_starts + transit_starts,
                data_gb=road_gb + transit_gb)


def limit(road, transit, options):
    low, high = 0, 1
    while estimate(high, road, transit, **options)['total'] <= 10:
        high *= 2
    while low + 1 < high:
        candidate = (low + high) // 2
        if estimate(candidate, road, transit, **options)['total'] <= 10:
            low = candidate
        else:
            high = candidate
    return low


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--infra-monthly', type=float, default=0, help='별도 네트워크·실행 인프라의 월 증분비')
    args = parser.parse_args()
    if args.infra_monthly < 0:
        parser.error('infra-monthly must be non-negative')
    road = Engine(1, 2, 4.353, 1, 10, 2, 1.3393)
    regional = Engine(2, 4, .235, 12, 10, 4, 2.1616)
    kr = Engine(8, 16, 1.291, 92, 20, 4, 1.0808)
    jp = Engine(8, 16, .880, 22, 20, 4, 1.0808)
    configurations = {
        'road_only': (),
        'regional_otp_10_percent': ((.10, regional),),
        'full_otp_sample_mix': ((31 / 96, kr), (26 / 96, jp)),
    }
    scenarios = {'baseline': {}, 'slow_data': {'bandwidth': 25}, 'retries': {'retry': .05},
                 'early_start_abandonment': {'abandoned': .20}, 'repeat_edits': {'edits': 2},
                 'paid_transfer': {'transfer': .01}}
    for name, config in configurations.items():
        for scenario, changes in scenarios.items():
            options = dict(infra=args.infra_monthly, **changes)
            print(json.dumps(dict(configuration=name, scenario=scenario, capacity=limit(road, config, options),
                                  costs=[estimate(n, road, config, **options) for n in (100, 1000, 10000)])))
