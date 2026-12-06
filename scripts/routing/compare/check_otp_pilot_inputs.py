"""Check that every source in a pinned OTP graph may be staged for a pilot."""
import argparse
from datetime import date
import json
from pathlib import Path
import re


REQUIRED_USES = {'fetch', 'store', 'derive', 'serve'}
SHA256 = re.compile(r'[0-9a-f]{64}')


def check(feeds, rights, day, required):
    blockers = []
    if not feeds:
        blockers.append('graph feed manifest is empty')
    for feed_id, feed in sorted(feeds.items()):
        grant = rights.get(feed_id, {})
        checksum = feed.get('sha256') or ''
        if (not SHA256.fullmatch(checksum) or grant.get('sha256') != checksum
                or not grant.get('license') or not str(grant.get('evidence', '')).startswith('https://')
                or not REQUIRED_USES.issubset(grant.get('uses', []))):
            blockers.append(f'{feed_id}: missing use rights for this source version')
    for feed_id in required:
        feed = feeds.get(feed_id, {})
        start = feed.get('loadedFrom') or feed.get('serviceFrom') or ''
        end = feed.get('loadedTo') or feed.get('serviceTo') or ''
        if (not start or not end or not start <= day <= end
                or feed.get('calendarSuspect') or feed.get('editionStale')):
            blockers.append(f'{feed_id}: requested date lacks reliable timetable coverage')
    return {'feeds': len(feeds), 'qualified': not blockers, 'blockers': blockers}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('manifest', type=Path)
    parser.add_argument('rights', type=Path)
    parser.add_argument('--date', type=date.fromisoformat, required=True)
    parser.add_argument('--required-feed', action='append', required=True)
    args = parser.parse_args()
    result = check(json.loads(args.manifest.read_text()), json.loads(args.rights.read_text()),
                   args.date.strftime('%Y%m%d'), args.required_feed)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    raise SystemExit(0 if result['qualified'] else 1)
