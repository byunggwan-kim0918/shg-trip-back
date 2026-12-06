"""Build the dated Japanese platform sample locally from pinned official feeds. No download."""
import argparse
from datetime import date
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


def sample(root, out):
    rights = json.loads(Path(__file__).with_name('verified').joinpath('jp-direct-202612.json').read_text())
    out.mkdir(parents=True, exist_ok=True)
    for feed, (region, pairs) in PAIRS.items():
        manifest = json.loads((root / region / 'graph' / 'feeds-manifest.json').read_text())
        grant = rights[feed]
        info = manifest[feed]
        if not info['official'] or grant['license'] != info['license'] or grant['evidence'] != info['source']:
            raise ValueError('source drift: ' + feed)
        index = build(root / 'sources' / 'gtfs' / (feed + '.gtfs.zip'), manifest, rights,
                      feed, date(2026, 12, 9), pairs)
        if {(s['origin'], s['destination']) for s in index['services']} != set(pairs):
            raise ValueError('missing service: ' + feed)
        data = json.dumps(index, separators=(',', ':'), sort_keys=True).encode()
        dest = out / (hashlib.sha256(data).hexdigest() + '.json')
        if not dest.exists():
            with dest.open('xb') as stream:
                stream.write(data)
        elif dest.read_bytes() != data:
            raise ValueError('unexpected index contents')
        print(feed, len(index['services']), dest.name)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', type=Path)
    parser.add_argument('out', type=Path)
    args = parser.parse_args()
    sample(args.root, args.out)
