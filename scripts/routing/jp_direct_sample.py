"""Build the dated Japanese platform sample locally from pinned official feeds. No download."""
import argparse
from datetime import date, timedelta
import hashlib
import json
from pathlib import Path

from direct_index import build

PAIRS = {
    'jbda-aketetsu-akechirailway': ('jp-chubu', [('11_01', '10_01')]),
    'jbda-anjocity-AnkuruBus': ('jp-chubu', [('1_01', '170_01')]),
    'mdb-3176': ('jp-kanto', [('107', '108'), ('501', '502'), ('613', '614')]),
    'jbda-kochi-suzakicity-GTFS-Susakicity_Ferry': ('jp-shikoku', [('21651_01', '21652_01')]),
    'jbda-kochi_pref-GTFS-Kochipref_Ferry': ('jp-shikoku', [('20000_01', '20001_01')]),
}


def sample(root, out, day=date(2026, 12, 9), days=1):
    rights = json.loads(Path(__file__).with_name('verified').joinpath('jp-direct-202612.json').read_text())
    out.mkdir(parents=True, exist_ok=True)
    for feed, (region, pairs) in PAIRS.items():
        manifest = json.loads((root / region / 'graph' / 'feeds-manifest.json').read_text())
        grant = rights[feed]
        info = manifest[feed]
        if not info['official'] or grant['license'] != info['license'] or grant['evidence'] != info['source']:
            raise ValueError('source drift: ' + feed)
        for offset in range(days):
            service_date = day + timedelta(days=offset)
            index = build(root / 'sources' / 'gtfs' / (feed + '.gtfs.zip'), manifest, rights,
                          feed, service_date, pairs)
            available = {(s['origin'], s['destination']) for s in index['services']}
            missing = sorted(set(pairs) - available)
            if missing and days == 1 and day == date(2026, 12, 9):
                raise ValueError('missing sample service: ' + feed)
            if missing:
                print(service_date, feed, 'not indexed', missing)
            if not available:
                continue
            data = json.dumps(index, separators=(',', ':'), sort_keys=True).encode()
            if len(data) > 8 << 20:
                raise ValueError('index exceeds provider file limit')
            dest = out / (hashlib.sha256(data).hexdigest() + '.json')
            if not dest.exists():
                with dest.open('xb') as stream:
                    stream.write(data)
            elif dest.read_bytes() != data:
                raise ValueError('unexpected index contents')
            print(service_date, feed, len(index['services']), dest.name)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', type=Path)
    parser.add_argument('out', type=Path)
    parser.add_argument('--day', type=date.fromisoformat, default=date(2026, 12, 9))
    parser.add_argument('--days', type=int, default=1)
    args = parser.parse_args()
    if not 1 <= args.days <= 14:
        parser.error('--days must be between 1 and 14')
    sample(args.root, args.out, args.day, args.days)
