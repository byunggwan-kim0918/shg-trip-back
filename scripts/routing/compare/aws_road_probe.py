"""Run a bounded, read-only road probe inside the isolated ARM Fargate task."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import hmac
import http.client
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import tempfile
import time
from urllib.parse import quote
from urllib.request import Request, urlopen


def emit(event, **fields):
    print(json.dumps(dict(event=event, **fields), ensure_ascii=False), flush=True)


def timed(start):
    return round((time.monotonic() - start) * 1000, 3)


def read_json(url, body=None):
    payload = None if body is None else json.dumps(body).encode()
    with urlopen(Request(url, payload, {'Content-Type': 'application/json'}), timeout=5) as response:
        return json.load(response)


def sign_s3(host, region, path, creds, now):
    day, stamp = now.strftime('%Y%m%d'), now.strftime('%Y%m%dT%H%M%SZ')
    digest = hashlib.sha256(b'').hexdigest()
    headers = {'host': host, 'x-amz-content-sha256': digest, 'x-amz-date': stamp,
               'x-amz-security-token': creds['Token']}
    signed = ';'.join(headers)
    canonical = '\n'.join(['GET', path, '', ''.join(f'{k}:{v}\n' for k, v in headers.items()), signed, digest])
    scope = f'{day}/{region}/s3/aws4_request'
    to_sign = f'AWS4-HMAC-SHA256\n{stamp}\n{scope}\n{hashlib.sha256(canonical.encode()).hexdigest()}'
    key = ('AWS4' + creds['SecretAccessKey']).encode()
    for step in (day, region, 's3', 'aws4_request'):
        key = hmac.digest(key, step.encode(), 'sha256')
    signature = hmac.digest(key, to_sign.encode(), 'sha256').hex()
    headers['Authorization'] = (f'AWS4-HMAC-SHA256 Credential={creds["AccessKeyId"]}/{scope}, '
                                f'SignedHeaders={signed}, Signature={signature}')
    return headers


def stage(folder, inputs, *, prefix='assets', allowed=('admins.sqlite', 'timezones.sqlite', 'valhalla.json', 'valhalla_tiles.tar')):
    host = f'{inputs["bucket"]}.s3.{inputs["region"]}.amazonaws.com'
    relative = os.environ['AWS_CONTAINER_CREDENTIALS_RELATIVE_URI']
    if not relative.startswith('/v2/credentials/'):
        raise ValueError('expected ECS task role')
    credentials = read_json('http://169.254.170.2' + relative)
    total = 0
    started = time.monotonic()
    for asset in inputs['assets']:
        name = asset['name']
        if name not in allowed:
            raise ValueError('unexpected pilot input')
        path = '/' + prefix + '/' + quote(name, safe='')
        headers = sign_s3(host, inputs['region'], path, credentials, datetime.now(timezone.utc))
        before = time.monotonic()
        connection = http.client.HTTPSConnection(host, timeout=12)
        checksum = hashlib.sha256()
        received = 0
        try:
            connection.request('GET', path, headers=headers)
            peer = connection.sock.getpeername()[0]
            with connection.getresponse() as response:
                if response.status != 200 or int(response.getheader('Content-Length', '0')) != asset['bytes']:
                    raise RuntimeError(f'unexpected S3 response for {name}: {response.status}')
                with (folder / name).open('xb') as output:
                    while True:
                        chunk = response.read(2 * 1024 * 1024)
                        if not chunk:
                            break
                        received += len(chunk)
                        checksum.update(chunk)
                        output.write(chunk)
            if received != asset['bytes'] or checksum.hexdigest() != asset['sha256']:
                raise ValueError(f'S3 content mismatch: {name}')
        finally:
            connection.close()
        total += received
        emit('s3_get', name=name, bytes=received, ms=timed(before), host=host, peer_ipv4=peer)
    emit('staged', s3_bytes=total, gets=len(inputs['assets']), range_gets=0, unpack_ms=0, ms=timed(started))


def counters(folder, pid=None):
    base = Path('/sys/fs/cgroup')
    names = ('memory.current', 'memory.peak', 'cpu.stat', 'io.stat', 'memory/memory.usage_in_bytes',
             'memory/memory.max_usage_in_bytes', 'cpuacct/cpuacct.usage')
    snapshot = {name: (base / name).read_text().strip() for name in names if (base / name).is_file()}
    snapshot['used_disk_bytes'] = shutil.disk_usage(folder).used
    if pid:
        lines = Path(f'/proc/{pid}/status').read_text().splitlines()
        snapshot['process'] = [line for line in lines if line.startswith(('VmRSS:', 'VmHWM:'))]
        snapshot['process_io'] = Path(f'/proc/{pid}/io').read_text().strip()
    metadata = os.environ.get('ECS_CONTAINER_METADATA_URI_V4')
    if metadata:
        stats = read_json(metadata + '/stats')
        snapshot['task_metadata_memory'] = {key: stats.get('memory_stats', {}).get(key)
                                            for key in ('usage', 'max_usage', 'limit')}
        snapshot['task_metadata_network'] = stats.get('networks')
    return snapshot


def engine_sample(config, folder, round_name):
    origin = (37.5547, 126.9707)
    palace = (37.5796, 126.9770)
    tokyo = (35.6812, 139.7671)
    shinjuku = (35.6896, 139.7006)

    def route(label, a, b, costing):
        started = time.monotonic()
        body = {'locations': [{'lat': lat, 'lon': lon} for lat, lon in (a, b)], 'costing': costing,
                'units': 'kilometers', 'date_time': {'type': 1, 'value': '2026-12-04T09:00'}}
        result = read_json('http://127.0.0.1:8002/route', body)['trip']['summary']
        if result['length'] <= 0 or result['time'] <= 0:
            raise ValueError('route missing')
        emit('route', round=round_name, sample=label, ms=timed(started), km=result['length'], seconds=result['time'])
        return result['length'], result['time']

    started = time.monotonic()
    with (folder / f'{round_name}.log').open('w') as log:
        runner = subprocess.Popen(['valhalla_service', str(config), '1'], stdout=log, stderr=subprocess.STDOUT)
        try:
            while True:
                try:
                    status = read_json('http://127.0.0.1:8002/status')
                    break
                except OSError:
                    if runner.poll() is not None or timed(started) > 10_000:
                        raise RuntimeError('Valhalla readiness failed')
                    time.sleep(.05)
            if status['version'] != '3.9.3':
                raise ValueError('unexpected Valhalla version')
            emit('ready', round=round_name, ms=timed(started), version=status['version'])
            first = route('kr-first', origin, palace, 'auto')
            if round_name == 'first':
                second = route('kr-same', origin, palace, 'auto')
                if first != second:
                    raise ValueError('same query changed on fixed tiles')
                batch = time.monotonic()
                with ThreadPoolExecutor(max_workers=2) as pool:
                    walks = pool.submit(route, 'kr-new-walk', origin, palace, 'pedestrian')
                    sea = pool.submit(route, 'jp-new-car', shinjuku, tokyo, 'auto')
                    walks.result(timeout=6)
                    sea.result(timeout=6)
                emit('batch', parallel=2, ms=timed(batch))
            emit('resources', round=round_name, **counters(folder, runner.pid))
            return first
        finally:
            runner.terminate()
            try:
                runner.wait(timeout=2)
            except subprocess.TimeoutExpired:
                runner.kill()
                runner.wait()


def deadline(signum, frame):
    raise TimeoutError('probe worker hit its wall-clock limit')


def main():
    started = time.monotonic()
    signal.signal(signal.SIGALRM, deadline)
    signal.alarm(118)
    inputs = json.loads(os.environ['ROAD_PILOT_INPUTS'])
    with tempfile.TemporaryDirectory(prefix='route-pilot-') as work:
        folder = Path(work)
        emit('before_stage', **counters(folder))
        stage(folder, inputs)
        config = folder / 'valhalla.json'
        data = json.loads(config.read_text())
        data['mjolnir'].update(tile_dir=str(folder / 'tiles'), tile_extract=str(folder / 'valhalla_tiles.tar'),
                               admin=str(folder / 'admins.sqlite'), timezone=str(folder / 'timezones.sqlite'))
        data['mjolnir'].pop('tile_url', None)
        data['httpd']['service']['listen'] = 'tcp://127.0.0.1:8002'
        config.write_text(json.dumps(data))
        first = engine_sample(config, folder, 'first')
        if engine_sample(config, folder, 'same-file-new-process') != first:
            raise ValueError('same query changed across processes')
        emit('finished', wall_ms=timed(started), db_connections=0, valkey_connections=0, provider_calls=0)


if __name__ == '__main__':
    main()
