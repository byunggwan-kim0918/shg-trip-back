"""교통 데이터 판의 최초 적재와 동일 판 재사용을 분리한다."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import tempfile
import time


SHA256 = re.compile(r'[0-9a-f]{64}')


def manifest_entries(content, *, road=False):
    entries = {}
    for line in content.decode('utf-8').splitlines():
        digest, separator, name = line.partition('  ')
        path = PurePosixPath(name)
        if (not separator or not SHA256.fullmatch(digest) or path.is_absolute() or not path.parts
                or '..' in path.parts or path in entries):
            raise ValueError('invalid data manifest entry')
        entries[path] = digest
    if road:
        required = {'valhalla.json', 'valhalla_tiles.tar', 'admins.sqlite', 'timezones.sqlite'}
        if not required.issubset(map(str, entries)):
            raise ValueError('incomplete road manifest')
    elif PurePosixPath('config.yml') not in entries:
        raise ValueError('config.yml not pinned')
    return entries


def copy_checked(source, target, digest):
    target.parent.mkdir(parents=True, exist_ok=True)
    checksum = hashlib.sha256()
    with source.open('rb') as data, target.open('xb') as out:
        for block in iter(lambda: data.read(1 << 20), b''):
            checksum.update(block)
            out.write(block)
        out.flush()
        os.fsync(out.fileno())
    if checksum.hexdigest() != digest:
        raise ValueError(f'data digest mismatch: {source.name}')


def file_state(root, entries):
    state = {}
    for relative in entries:
        file = root / relative
        metadata = file.lstat()
        if not stat.S_ISREG(metadata.st_mode) or not file.resolve().is_relative_to(root):
            raise ValueError('snapshot contains a non-regular file')
        state[str(relative)] = [metadata.st_ino, metadata.st_size, metadata.st_mtime_ns]
    return state


def stage(source, manifest, expected, root, *, road=False):
    content = manifest.read_bytes()
    if not SHA256.fullmatch(expected) or hashlib.sha256(content).hexdigest() != expected:
        raise ValueError('manifest digest mismatch')
    entries = manifest_entries(content, road=road)
    source = source.resolve(strict=True)
    root.mkdir(parents=True, exist_ok=True)
    root = root.resolve(strict=True)
    version = root / expected
    # 실행자 캐시가 사설 디렉터리일 때 같은 판의 적재와 공개를 한 번으로 제한한다.
    with (root / (expected + '.lock')).open('a+b') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if version.exists():
            if version.is_symlink() or (version / 'SHA256SUMS').read_bytes() != content:
                raise ValueError('existing snapshot is not valid')
            if file_state(version / 'data', entries) != json.loads((version / 'files.json').read_text()):
                raise ValueError('existing snapshot was modified')
            return version / 'data', True
        if road:
            size = sum((source / name).stat().st_size for name in entries)
            if size > shutil.disk_usage(root).free:
                raise OSError('insufficient disk for new road version')
        with tempfile.TemporaryDirectory(dir=root, prefix='.stage-') as temporary:
            target = Path(temporary) / 'snapshot'
            for relative, digest in entries.items():
                path = source / relative
                if path.is_symlink() or not path.resolve(strict=True).is_relative_to(source) or not path.is_file():
                    raise ValueError('data files must be regular files inside the source directory')
                copy_checked(path, target / 'data' / relative, digest)
            (target / 'SHA256SUMS').write_bytes(content)
            (target / 'files.json').write_text(json.dumps(file_state(target / 'data', entries)))
            target.rename(version)
        return version / 'data', False


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('manifest', type=Path)
    parser.add_argument('manifest_sha256')
    parser.add_argument('cache', type=Path)
    parser.add_argument('--road', action='store_true')
    args = parser.parse_args()
    began = time.monotonic()
    path, reused = stage(args.source, args.manifest, args.manifest_sha256, args.cache, road=args.road)
    print(json.dumps({'path': str(path), 'reused': reused, 'seconds': round(time.monotonic() - began, 3)}))
