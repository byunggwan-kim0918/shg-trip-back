"""도로 독립 실행과 OTP 추가 실행의 서울 리전 비용 가정."""
import argparse
from collections import Counter
from dataclasses import dataclass, replace
import json
from math import ceil
from pathlib import Path
from typing import Optional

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
    archive_bytes: Optional[int] = None
    unpack_seconds: float = 0

    @property
    def download_gb(self):
        return self.data_gb if self.archive_bytes is None else self.archive_bytes / 1e9

    def runs(self, trips, *, bandwidth, edits, retry, abandoned, transfer, range_mib):
        generates = ceil(trips)
        edit_runs = ceil(trips * edits)
        abandoned_runs = ceil(trips * abandoned)
        retries = ceil((generates + edit_runs) * retry)
        starts = generates + edit_runs + abandoned_runs + retries
        # 이미지 준비 시간과 데이터 전송은 반복 실행마다 부담한다.
        cold = 15 + self.download_gb * 1000 / bandwidth + self.unpack_seconds + self.init_seconds
        pay = (
            (generates + retries) * fargate(self.cpu, self.memory, cold + self.generation_seconds)
            + edit_runs * fargate(self.cpu, self.memory, cold + self.edit_seconds)
            + abandoned_runs * fargate(self.cpu, self.memory, cold)
        )
        data_gb = self.download_gb * starts
        gets = 1 + ceil(self.download_gb * 1e9 / (range_mib * (1 << 20))) if range_mib else 2
        return pay + starts * (gets * GET + LOGS) + data_gb * transfer, data_gb, starts

    def fixed(self):
        # 두 데이터 판, 1 GB 이미지 보관 및 저빈도 검증 로그의 추정 단가.
        return self.maintenance + 2 * self.download_gb * .025 + .10 + .20


def estimate(count, road, transit, *, bandwidth=100, edits=.3, retry=0, abandoned=0, transfer=0, infra=0, range_mib=0):
    options = dict(bandwidth=bandwidth, edits=edits, retry=retry, abandoned=abandoned, transfer=transfer, range_mib=range_mib)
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


def recorded_otp_demand(files):
    """Recount existing DraftEvalRunner results without making provider calls."""
    counts = Counter()
    provider_jobs, provider_calls, provider_hits = Counter(), Counter(), Counter()
    seen = set()

    def is_otp(provider):
        return provider == 'otp' or (provider or '').startswith('otp-')

    def scheduled_legs(route):
        return [leg for leg in route['legs'] if leg['mode'] not in ('WALK', 'CAR', 'TAXI', 'BICYCLE')]

    for path in files:
        with path.open(encoding='utf-8') as source:
            for line in source:
                trip = json.loads(line)
                if trip['id'] in seen:
                    raise ValueError(f"duplicate replay ID: {trip['id']}")
                seen.add(trip['id'])
                metrics = trip['routes']
                trip_calls = {p: n for p, n in metrics['providerCalls'].items() if is_otp(p) and n > 0}
                trip_hits = {p: n for p, n in metrics['cacheHits'].items() if is_otp(p) and n > 0}
                provider_jobs.update(trip_calls.keys())
                provider_calls.update(trip_calls)
                provider_hits.update(trip_hits)
                calls, hits = sum(trip_calls.values()), sum(trip_hits.values())
                selected = [step['route'] for step in trip['steps']
                            if step.get('route') and is_otp(step['route'].get('provider'))]
                scheduled = [route for route in selected if route['status'] == 'FOUND'
                             and route.get('basis') != 'ROAD_NETWORK' and scheduled_legs(route)]
                complex_route = any(len(scheduled_legs(r)) > 1 or (r.get('transfers') or 0) > 0
                                    or 'connected access' in (r.get('note') or '') for r in scheduled)
                counts.update({
                    'trips': 1, 'otp_call_trips': bool(calls), 'otp_calls': calls,
                    'otp_hit_trips': bool(hits), 'otp_hits': hits, 'otp_cache_only_trips': bool(hits and not calls),
                    'no_otp_query_trips': not (calls or hits), 'otp_selected_trips': bool(selected),
                    'otp_complex_trips': complex_route, 'otp_direct_candidates': bool(scheduled and not complex_route),
                    'otp_selected_without_scheduled_route': bool(selected and not scheduled),
                    'official_only_otp_trips': bool(scheduled and all(r.get('basis') == 'OFFICIAL_SCHEDULE'
                                                                     for r in scheduled)),
                })
    if not seen:
        raise ValueError('evaluation records are empty')
    return dict(counts, by_provider={
        p: dict(trips=provider_jobs[p], calls=provider_calls[p], cache_hits=provider_hits[p])
        for p in sorted(provider_jobs.keys() | provider_hits.keys())
    })


def recorded_backend(trips, records, *, otp_bundles=None, memory_gib=1, edits=.30, retry=.05):
    """One start per itinerary/provider. Berlin timings are a small-graph pricing proxy."""
    base = shared_backend(trips, otp_share=0, memory_gib=memory_gib, edits=edits, retry=retry)
    factor = trips / records['trips'] * (1 + edits) * (1 + retry)
    providers = {p: stats for p, stats in records['by_provider'].items() if stats['trips']}
    bundles = len(providers) if otp_bundles is None else otp_bundles
    fixed = bundles * (2.1616 + 2 * .483 * .025 + .30)
    cost = fixed
    starts = calls = 0
    for stats in providers.values():
        runs = ceil(stats['trips'] * factor)
        queries = ceil(stats['calls'] * factor)
        seconds = 88 + (stats['calls'] / stats['trips'] - 1) * .894
        cost += runs * (fargate(2, 4, seconds) + 2 * GET) + queries * LOGS
        starts += runs
        calls += queries
    return dict(trips=trips, road=base['road'], otp=cost, starts=starts, calls=calls,
                otp_bundles=bundles, total=base['total'] + cost)


def shared_backend(trips, *, otp_share, regions=1, deploys=4, edits=.30, retry=.05,
                   memory_gib=0, transfer=0, provider=0, database=0, cache=0):
    """같은 태스크에서 CLI를 쓰는 가정. 소권역 OTP의 단발 실행은 비동기만 계산한다."""
    if not 0 <= otp_share <= 1:
        raise ValueError('OTP share must be between 0 and 1')
    from cost import ARM_MEMORY_HOUR
    runs = ceil(trips * 94 / 96 * (1 + edits) * (1 + retry))
    otp_runs = ceil(trips * otp_share * (1 + edits) * (1 + retry))
    road_bytes_gb = 4.495
    otp_bytes_gb = .483
    # 두 판과 갱신, 이미지와 관측 고정분. 예비비는 앱 전체에 한 번만 둔다.
    road = 2 + regions * (1.3393 + 2 * road_bytes_gb * .025 + .30)
    road += runs * LOGS + deploys * regions * (4 * GET + road_bytes_gb * transfer)
    otp = 0
    if otp_share:
        otp = regions * (2.1616 + 2 * otp_bytes_gb * .025 + .30)
        otp += otp_runs * (fargate(2, 4, 88) + LOGS + 2 * GET + otp_bytes_gb * transfer)
    infrastructure = memory_gib * ARM_MEMORY_HOUR * 730 + database + cache
    return dict(trips=trips, road=road, otp=otp, starts=otp_runs,
                transfer_gb=deploys * regions * road_bytes_gb + otp_runs * otp_bytes_gb,
                total=road + otp + infrastructure + provider)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--replay', type=Path, nargs='+', help='기존 일정 평가 JSONL 집계와 요청 비중별 비용')
    parser.add_argument('--infra-monthly', type=float, default=0, help='별도 네트워크·실행 인프라의 월 증분비')
    parser.add_argument('--compressed-inputs', action='store_true', help='이전 AWS 검증의 압축 입력 크기 사용')
    parser.add_argument('--download-range-mib', type=int, default=0, help='0이면 입력과 매니페스트를 각각 한 번 조회')
    args = parser.parse_args()
    if args.infra_monthly < 0:
        parser.error('infra-monthly must be non-negative')
    if args.download_range_mib < 0:
        parser.error('download-range-mib must be non-negative')
    if args.replay:
        counts = recorded_otp_demand(args.replay)
        print(json.dumps({'replay': counts}))
        for bundles in (1, None):
            print(json.dumps({'scenario': 'recorded_provider_calls',
                              'costs': [recorded_backend(n, counts, otp_bundles=bundles)
                                        for n in (100, 1000, 10000)]}))
        for key in ('otp_complex_trips', 'otp_call_trips'):
            share = counts[key] / counts['trips']
            print(json.dumps({'demand': key, 'share': share,
                              'costs': [dict(
                                  shared_backend(n, otp_share=share),
                                  with_3gib=shared_backend(n, otp_share=share, memory_gib=1)['total'],
                              ) for n in (100, 1000, 10000)]}))
        raise SystemExit(0)
    road = Engine(1, 2, 4.353, 1, 10, 2, 1.3393)
    regional = Engine(2, 4, .235, 12, 10, 4, 2.1616)
    kr = Engine(8, 16, 1.291, 92, 20, 4, 1.0808)
    jp = Engine(8, 16, .880, 22, 20, 4, 1.0808)
    if args.compressed_inputs:
        # 기존 CodeBuild 측정의 압축 파일. 도로 압축 해제는 단독 실측이 없어 15초를 가정한다.
        road = replace(road, archive_bytes=1877451309, unpack_seconds=15)
        kr = replace(kr, archive_bytes=593117365, unpack_seconds=9.956)
        jp = replace(jp, archive_bytes=449364933, unpack_seconds=8.792)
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
            options = dict(infra=args.infra_monthly, range_mib=args.download_range_mib, **changes)
            print(json.dumps(dict(configuration=name, scenario=scenario, capacity=limit(road, config, options),
                                  costs=[estimate(n, road, config, **options) for n in (100, 1000, 10000)])))
