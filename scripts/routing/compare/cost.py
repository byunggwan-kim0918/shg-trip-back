"""서울 리전의 가격과 고정 입력 측정값을 사용한 가설별 계산. 계정 무료 한도는 적용하지 않는다."""
import argparse
import json
import math
from pathlib import Path


BUDGET = 10
BASE = 4.9046
RESERVE = 2
ARM_CPU_HOUR = .03725
ARM_MEMORY_HOUR = .00409
LAMBDA_GIB_SECOND = .0000133334
LAMBDA_DISK_GIB_SECOND = .0000000352
LAMBDA_REQUEST = .0000002
GET = .0035 / 10000
LOGS = .00002 * (.76 + .0314)


def fargate(cpu, memory, seconds):
    return max(60, math.ceil(seconds)) * (cpu * ARM_CPU_HOUR + memory * ARM_MEMORY_HOUR) / 3600


def transit_invocation(strategy, sample, count, bandwidth_mb_per_second):
    # 96건 표본의 273건 조회 / 57건 대중교통 일정. 1회 편집에서도 동일 프로세스를 재사용할 수 있다.
    stage = sample['bytes'] / 1e6 / bandwidth_mb_per_second
    run = sample['readySeconds'] + sample['firstSeconds'] + (count - 1) * sample['warmP95Seconds']
    if strategy == 'lambda':
        # ZIP 해제·검증 포함이 필요한 구간은 별도의 파일럿 가정으로 더한다.
        seconds = 5 + stage + run
        return seconds * (2 * LAMBDA_GIB_SECOND + 3.5 * LAMBDA_DISK_GIB_SECOND) + LAMBDA_REQUEST
    return fargate(2, sample['memoryGiB'], 15 + stage + run)


def price(count, samples, strategy, *, bandwidth=100, edits=.3, abandoned=0, group=1, hit=0, cross_az=0,
          retry=0, otp_samples=None, otp_fraction=0):
    # 96건 표본의 대중교통 일정을 한국·일본 관측 비율대로 분배한다. 간토를 다른 일본 권역에 대입한 가정이다.
    abandoned_starts = math.ceil(count * abandoned)
    transit = 0
    fallback = 0
    transit_starts = 0
    downloaded = 0
    for index, (sample, demand) in enumerate(zip(samples, (31, 26))):
        gens = math.ceil(count * demand / 96 * (1 - hit) / group)
        edit_runs = math.ceil(count * demand / 96 * edits * (1 - hit))
        abandons = math.ceil(abandoned_starts * demand / 57)
        repeated_gens = math.ceil(gens * retry)
        repeated_edits = math.ceil(edit_runs * retry)
        transit += (gens + repeated_gens) * transit_invocation(strategy, sample, 5 * group, bandwidth)
        transit += (edit_runs + repeated_edits + abandons) * transit_invocation(strategy, sample, 1, bandwidth)
        region_starts = gens + repeated_gens + edit_runs + repeated_edits + abandons
        transit_starts += region_starts
        downloaded += region_starts * sample['bytes'] / 1e9
        if otp_samples is not None:
            otp = otp_samples[index]
            fallback_gens = math.ceil(gens * otp_fraction)
            fallback_edits = math.ceil(edit_runs * otp_fraction)
            fallback += fallback_gens * transit_invocation('fargate', otp, 5 * group, bandwidth)
            fallback += fallback_edits * transit_invocation('fargate', otp, 1, bandwidth)
            transit_starts += fallback_gens + fallback_edits
            downloaded += (fallback_gens + fallback_edits) * otp['bytes'] / 1e9
    road_runs = math.ceil(count * 94 / 96 * (1 + edits) * (1 - hit))
    road = road_runs * fargate(.5, 2, 15 + 4400 / bandwidth + 10)
    downloaded += road_runs * 4.4
    starts = transit_starts + road_runs
    requests_logs = starts * (2 * GET + LOGS)
    total = BASE + RESERVE + transit + fallback + road + requests_logs + downloaded * cross_az
    return {'trips': count, 'starts': starts, 'transit': round(transit, 4), 'road': round(road, 4),
            'fallback': round(fallback, 4), 'requestLogs': round(requests_logs, 4),
            'downloadGB': round(downloaded, 2), 'total': round(total, 4)}


def capacity(samples, strategy, **options):
    low, high = 0, 10_001
    while low + 1 < high:
        test = (low + high) // 2
        if price(test, samples, strategy, **options)['total'] <= BUDGET:
            low = test
        else:
            high = test
    return low


def sample(root, region, engine, result=None):
    run = json.loads((result or (root / f'results/{region}-{engine}.json')).read_text())
    folder = root / region / engine
    if engine.startswith('motis'):
        size = sum(p.stat().st_size for p in (folder / 'data').rglob('*') if p.is_file())
    else:
        size = (folder / 'graph.obj').stat().st_size
    memory = max(4, math.ceil(run['peakRssBytes'] / (1 << 30)) + 1)
    return {'bytes': size, 'memoryGiB': memory,
            'readySeconds': run['readySeconds'], 'firstSeconds': run['cases'][0]['ms'] / 1000,
            'warmP95Seconds': run['warm']['p95Ms'] / 1000}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('experiment', type=Path)
    parser.add_argument('--engine', choices=('motis-2.11.4', 'otp-2.8.1', 'otp-2.10.0'), default='motis-2.11.4')
    parser.add_argument('--single-worker-results', type=Path)
    args = parser.parse_args()
    regions = ('kr', 'jp-kanto')
    if args.single_worker_results and not args.engine.startswith('motis'):
        parser.error('single-worker results are for the isolated MOTIS experiment')
    samples = [sample(args.experiment, region, args.engine,
                      args.single_worker_results / f'{region}-single-worker.json' if args.single_worker_results else None)
               for region in regions]
    scenarios = {'confirmed': {}, 'repeatEdits': {'edits': 2}, 'abandoned': {'abandoned': .2},
                 'slowTransfer': {'bandwidth': 25}, 'crossAz': {'cross_az': .01},
                 'hypotheticalReuse': {'group': 2, 'hit': .5}, 'retry5': {'retry': .05}}
    if args.engine.startswith('motis'):
        otp = [sample(args.experiment, region, 'otp-2.8.1') for region in regions]
        scenarios.update({'otpExceptions10': {'otp_samples': otp, 'otp_fraction': .1},
                          'otpEveryRoute': {'otp_samples': otp, 'otp_fraction': 1}})
    strategies = ('fargate', 'lambda') if args.engine.startswith('motis') else ('fargate',)
    for strategy in strategies:
        for scenario, options in scenarios.items():
            print(json.dumps({'engine': args.engine, 'strategy': strategy, 'scenario': scenario, 'inputs': options, 'samples': samples,
                              'capacity': capacity(samples, strategy, **options),
                              'costs': [price(n, samples, strategy, **options) for n in (100, 1000, 10000)]}))
