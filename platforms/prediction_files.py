"""Inventory shared by the native build, archive and offline installer."""
import hashlib
from pathlib import Path

INDEX = 'prediction.sha256'
CATALOG = Path(__file__).parent / 'src/prediction-files.tsv'


def components(phone=False):
    """File name, feature group and size limit in MiB for desktop/iOS."""
    seen = set()
    for line in CATALOG.read_text('ascii').splitlines():
        name, group, desktop_mb, mobile_mb = line.split('\t')
        if name in seen or Path(name).name != name or not name.endswith(('.tsv', '.bin')):
            raise ValueError(f'Invalid prediction catalog entry {name!r}')
        seen.add(name)
        yield name, group, int(mobile_mb if phone else desktop_mb) << 20


def inventory(directory, groups, *, phone=False):
    """Return the exact, ordered checksum list. Fail on stale or missing files."""
    lines = []
    size = 0
    for name, feature, limit in components(phone):
        path = directory / name
        if feature not in groups:
            if path.exists():
                raise ValueError(f'Unexpected prediction file: {name}')
            continue
        if not path.is_file() or path.is_symlink() or not 0 < path.stat().st_size <= limit:
            raise ValueError(f'Missing or invalid prediction file: {name}')
        # The compact index stays on disk. Its separate per-file cap also
        # applies to updates. Retain the original limit on all other files.
        if name != 'exact-zh.bin':
            size += path.stat().st_size
        lines.append(f'{hashlib.sha256(path.read_bytes()).hexdigest()}  {name}\n')
    if phone and (size > 42 << 20 or 'nine' not in groups):
        raise ValueError('A mobile pack needs both nine-key files and must fit in 42 MiB excluding the exact index')
    return ''.join(lines).encode('ascii')


def release_files(directory, desktop):
    groups = {'base', 'rare', 'chat', 'letters', 'keys', 'words', 'spelling', 'common'}
    if not desktop:
        groups.update(('nine', 'short', 'clauses', 'spans'))
    if (directory / INDEX).read_bytes() != inventory(directory, groups, phone=not desktop):
        raise ValueError(f'Stale prediction inventory: {directory}')
    yield directory / INDEX
    for name, feature, _ in components():
        if feature in groups:
            yield directory / name
