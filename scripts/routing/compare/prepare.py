"""기존 OTP 빌드의 정규화된 입력을 OTP와 MOTIS의 독립 실험에 고정한다."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
from urllib.parse import unquote, urlsplit


def pin(inputs, source, destination):
    target = destination / source.name
    shutil.copyfile(source, target)
    digest = hashlib.sha256()
    with target.open('rb') as data:
        for block in iter(lambda: data.read(1 << 20), b''):
            digest.update(block)
    inputs.append({'file': source.name, 'sha256': digest.hexdigest(), 'bytes': target.stat().st_size})
    return target


def prepare(source, output, start, end, days):
    # 입력 파일과 설정을 별도 디렉터리에 고정해야 그래프 교체에 영향을 받지 않는다.
    config = json.loads((source / 'build-config.json').read_text())
    output.mkdir(parents=True)
    files = output / 'inputs'
    files.mkdir()
    inputs = []
    osm = pin(inputs, source / 'region.osm.pbf', files)
    feeds = {}
    tags = {}
    for entry in config['transitFeeds']:
        url = urlsplit(entry['source'])
        if entry['type'] != 'gtfs' or url.scheme != 'file' or url.netloc:
            raise ValueError('expected local GTFS input')
        pinned = pin(inputs, source / Path(unquote(url.path)).name, files)
        feed_id = entry['feedId']
        if feed_id in tags.values():
            raise ValueError(f'duplicate feed: {feed_id}')
        entry['source'] = pinned.as_uri()
        # MOTIS는 데이터셋 태그에 밑줄을 허용하지 않는다. 원본 ID는 바꾸지 않는다.
        tag = f'f{len(tags):03d}'
        tags[tag] = feed_id
        feeds[tag] = {'path': str(pinned), 'extend_calendar': False}
    manifest = {'start': start, 'end': end, 'files': inputs, 'motisFeedIds': tags}
    (output / 'inputs.json').write_text(json.dumps(manifest, indent=2) + '\n')
    config.update(transitServiceStart=start, transitServiceEnd=end)
    for version in ('otp-2.8.1', 'otp-2.10.0'):
        folder = output / version
        folder.mkdir()
        (folder / osm.name).symlink_to(osm)
        (folder / 'build-config.json').write_text(json.dumps(config, indent=2))
        (folder / 'router-config.json').write_text(json.dumps({'server': {'apiProcessingTimeout': '10s'}, 'updaters': []}))
    motis = output / 'motis-2.11.4'
    motis.mkdir()
    motis_config = {
        'osm': str(osm), 'street_routing': True, 'osr_footpath': True,
        'geocoding': False, 'reverse_geocoding': False, 'elevators': False,
        'timetable': {'first_day': start, 'num_days': days, 'railviz': False, 'with_shapes': True,
                      'merge_dupes_intra_src': False, 'merge_dupes_inter_src': False,
                      'datasets': feeds},
        'server': {'host': '127.0.0.1', 'port': 18085},
    }
    # MOTIS는 JSON도 YAML 설정으로 읽는다.
    (motis / 'config.yml').write_text(json.dumps(motis_config, indent=2))


if __name__ == '__main__':
    from datetime import date

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('otp_graph', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--from-date', type=date.fromisoformat, required=True)
    parser.add_argument('--until-date', type=date.fromisoformat, required=True)
    args = parser.parse_args()
    days = (args.until_date - args.from_date).days + 1
    if not 1 <= days <= 400:
        parser.error('expected 1–400 service days')
    prepare(args.otp_graph.resolve(strict=True), args.output.resolve(), str(args.from_date), str(args.until_date), days)
