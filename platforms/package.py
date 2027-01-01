#!/usr/bin/env python3
"""Build portable preview ZIPs from a native install and/or prepared Xcode project.

Explicit input lists keep build trees, app signing material, test hosts, training
streams, Xcode user state and local input history out of the packages.
"""
import argparse
from hashlib import sha256
from pathlib import Path
import posixpath
import re
import tempfile
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

if __package__:
    from .prediction_files import release_files
    from .appearance import backdrop_files
else:
    from prediction_files import release_files
    from appearance import backdrop_files

ROOT = Path(__file__).resolve().parents[1]
APPLE = ROOT / 'platforms/apple'
GUIDE = ROOT / 'docs/native-input.md'
GUIDE_FILES = ('portability.md', 'decoder-unification.md',
               'runtime-architecture.md', 'shared-architecture.md', 'extensions.md', 'desktop.md', 'desktop-validation.md', 'keyboard-appearance.md', 'interest-dictionaries.md', 'word-pack-format.md',
               'images/desktop-switcher.png', 'images/desktop-language.png',
               'images/desktop-ubuntu.png', 'images/desktop-methods.png', 'images/desktop-ink.png',
               'images/desktop-win.png', 'images/desktop-win-looks.png', 'images/desktop-win-large.png',
               'images/desktop-linux-looks.png', 'images/appearance-picker.png', 'images/appearance-android-liquid.png',
               'images/appearance-frosted-light.png', 'images/appearance-frosted-dark.png',
               'images/appearance-contrast-light.png', 'images/appearance-contrast-dark.png',
               'images/appearance-mechanical-light.png', 'images/appearance-mechanical-dark.png',
               'images/appearance-liquid-light.png', 'images/appearance-liquid-dark.png',
               'images/appearance-linux.png', 'images/appearance-linux-candidates.png',
               'images/edition-porcelain.png', 'images/edition-neon.png', 'images/edition-typewriter.png',
               'native-evaluation.tsv', 'english-resources.md', 'cold-initials.md',
               'common-frequency.md', 'common-frequency.tsv', 'handwriting-frequency.tsv',
               'dialogue-prediction.md', 'dialogue-prediction.tsv', 'dialogue-cases.sha256',
               'fields-prediction.md', 'fields-prediction.tsv', 'fields-cases.sha256',
               'android-0.2.14-replay.tsv',
               'cold-native.tsv', 'cold-android.tsv',
               'nine-key-initials.md', 'nine-native.tsv', 'nine-android.tsv', 'nine-latency.tsv')
EXAMPLES = ('v1.tsv', 'v1.txt', 'v2.tsv', 'v2.txt', 'Prelude.tsv')
EXTENSIONS = ('qwertz.tsv', 'colemak.tsv', 'left-hand.tsv', 'reach.tsv', 'lagoon.tsv', 'apricot.tsv')
ASSETS = ('english.bin', 'LICENSE', 'THIRD_PARTY_NOTICES.md')
APPLE_FILES = ('Shared/*.h', 'Shared/*.m', 'macOS/*.h', 'macOS/*.m', 'macOS/Info.plist',
               'iOS/*.h', 'iOS/*.m', 'iOS/*.plist', 'iOS/*.entitlements', 'Prelude.xcodeproj/project.pbxproj',
               'Prelude.xcodeproj/xcshareddata/xcschemes/*.xcscheme')


def matches(base, patterns):
    for pattern in patterns:
        files = sorted(base.glob(pattern))
        if not files:
            raise FileNotFoundError(base / pattern)
        for path in files:
            yield path, path.relative_to(base).as_posix()


def assets(base, desktop):
    yield from release_files(base, desktop)
    for name in ASSETS:
        yield base / name
    if desktop:
        for src in backdrop_files():
            dest = base / 'preview' / src.name
            if dest.read_bytes() != src.read_bytes():
                raise ValueError(f'Rebuild preview assets: {dest}')
            yield dest
        for name in ('assist.tsv', 'ink.bin', 'shapes.tsv', 'hand-readings.tsv'):
            yield base / name
    for notice in sorted((ROOT / 'licenses').glob('*.txt')):
        yield base / 'licenses' / notice.name
    for name in ('LICENSE', 'THIRD_PARTY_NOTICES.md'):
        if (base / name).read_bytes() != (ROOT / name).read_bytes():
            raise ValueError(f'Rebuild with current notices: {base}')
    expected = ROOT / ('data/desktop.bin' if desktop else 'prediction/phone.bin')
    if (base / 'sentence.bin').read_bytes() != expected.read_bytes():
        raise ValueError(f'Unexpected character model: {base}')
    for name in ('exact-zh.bin', 'dialogue-zh.bin', 'fields-zh.bin', 'dialogue-next.bin', 'classics.bin'):
        if (base / name).read_bytes() != (ROOT / 'prediction' / name).read_bytes():
            raise ValueError(f'Unexpected prediction data: {base / name}')
    if not desktop:
        # prepare.py repacks nine-initials.bin into the native P9N1 format.
        # The other nine-key tables must be the checked-in originals.
        for name in ('nine-order.bin', 'nine-short.bin', 'nine-phrases.bin', 'nine-spans.bin'):
            if (base / name).read_bytes() != (ROOT / 'prediction' / name).read_bytes():
                raise ValueError(f'Unexpected nine-key data: {base / name}')
    if (base / 'spelling.bin').read_bytes() != (ROOT / 'data/spelling.bin').read_bytes():
        raise ValueError(f'Unexpected spelling model: {base}')


def manual():
    yield GUIDE, 'README.md'
    yield from matches(GUIDE.parent, GUIDE_FILES)
    for name in EXAMPLES:
        yield ROOT / 'prediction/examples' / name, 'examples/' + name
    for name in EXTENSIONS:
        yield ROOT / 'extensions/examples' / name, 'extensions/' + name


def windows(folder):
    yield from manual()
    yield from matches(folder, ['Prelude.dll', 'Prelude32.dll', 'PreludeSettings.exe', 'prelude-settings.exe', 'register.cmd', 'unregister.cmd'])
    # A build with the engine inside the DLL has no service.
    for name in ('PreludeServer.exe', 'PreludeServer32.exe', 'prelude-local.exe'):
        if (folder / name).is_file():
            yield folder / name, name
    for p in assets(folder / 'data', True):
        yield p, p.relative_to(folder).as_posix()


def macos(bundle):
    """Include the IMK binary, icon and resource set, never user state."""
    yield from manual()
    contents = bundle / 'Contents'
    dest = 'Prelude.app/Contents/'
    for name in ('Info.plist', 'MacOS/Prelude', 'Resources/Prelude.png'):
        yield contents / name, dest + name
    for name in ('PkgInfo', '_CodeSignature/CodeResources'):
        if (contents / name).exists():
            yield contents / name, dest + name
    for path in assets(contents / 'Resources/data', True):
        yield path, dest + path.relative_to(contents).as_posix()


def apple():
    yield from manual()
    yield from matches(APPLE, APPLE_FILES)
    built = APPLE / 'Generated'
    for sdk in ('macosx', 'iphoneos', 'iphonesimulator'):
        for arch in (['arm64'] if sdk == 'iphoneos' else ['arm64', 'x86_64']):
            p = built / sdk / arch / 'libprelude.a'
            yield p, p.relative_to(APPLE).as_posix()
    for sdk in ('macosx', 'ios'):
        for p in assets(built / sdk / 'data', sdk == 'macosx'):
            yield p, p.relative_to(APPLE).as_posix()
    yield from matches(APPLE, ['Generated/Prelude.png', 'Generated/include/prelude*.h'])


def source():
    patterns = [
        'LICENSE', 'THIRD_PARTY_NOTICES.md', 'licenses/*.txt',
        'flake.nix', 'flake.lock', 'nix/*.nix', 'nix/check-local.sh', 'docs/nix.md',
        'docs/native-input.md', 'docs/daily-prediction/streams.sha256',
        'engine/decoder/Cargo.toml', 'engine/decoder/src/*.rs', 'engine/decoder/tests/*.rs',
        'engine/Cargo.toml', 'engine/Cargo.lock', 'engine/include/prelude*.h', 'engine/include/prelude*.hpp',
        'common/typing_rules.py', 'common/generate.py', 'common/learning_rules.py', 'common/prediction_components.py', 'common/keyboard_extensions.py',
        'common/check.py', 'common/tests/typing_probe.rs', 'common/tests/TypingProbe.java',
        'training/languages/reading.py', 'android/src/com/shurufa/ime/KeyGeometry.java',
        'android/src/com/shurufa/ime/JamoKeys.java', 'android/src/com/shurufa/ime/LanguageProfile.java',
        'android/src/com/shurufa/ime/ScriptInput.java',
        'android/src/com/shurufa/ime/ExtensionSpec.java', 'android/src/com/shurufa/ime/LearningRules.java',
        'android/src/com/shurufa/ime/TypingRules.java', 'android/src/com/shurufa/ime/PredictionSpec.java',
        'platforms/Cargo.toml', 'platforms/Cargo.lock', 'platforms/core/Cargo.toml', 'platforms/src/*.rs', 'platforms/src/ui.tsv', 'platforms/src/prediction-files.tsv',
        'platforms/src/keyboard/*.rs', 'platforms/src/local/*.rs', 'platforms/src/local/terminal/*.rs', 'platforms/src/predictions/*.rs', 'extensions/cases.tsv',
        'engine/src/*.rs', 'engine/src/native/*.rs', 'engine/src/bin/*.rs', 'engine/tests/*.rs',
        'platforms/CMakeLists.txt', 'platforms/*.py', 'platforms/apple/prepare.py',
        'platforms/apple/.gitignore', 'platforms/linux/CMakeLists.txt', 'platforms/linux/*.conf',
        'platforms/linux/options.cmake', 'platforms/linux/deb-options.cmake',
        'platforms/linux/*.cpp', 'platforms/linux/*.h', 'platforms/linux/*.sh',
        'platforms/linux/prelude.xml.in', 'platforms/linux/default.nix',
        'platforms/linux/console/unifont-18.0.02.hex.gz',
        'platforms/linux/direct/CMakeLists.txt', 'platforms/linux/direct/*.cpp', 'platforms/linux/direct/*.h',
        'platforms/linux/direct/*.json', 'platforms/linux/direct/*.in', 'platforms/linux/direct/session.cmake',
        'platforms/linux/direct/protocol/*.xml', 'platforms/linux/desktop/wayland.cmake',
        'platforms/linux/global/CMakeLists.txt', 'platforms/linux/global/*.h', 'platforms/linux/global/*.cpp',
        'platforms/linux/global/*.in', 'platforms/linux/global/gnome/*.js', 'platforms/linux/global/gnome/*.json',
        'platforms/linux/desktop/CMakeLists.txt', 'platforms/linux/desktop/*.cpp',
        'platforms/linux/desktop/*.h', 'platforms/linux/desktop/*.qml',
        'platforms/linux/desktop/client/CMakeLists.txt', 'platforms/linux/desktop/client/default.nix',
        'platforms/linux/desktop/client/*.cpp', 'platforms/linux/desktop/client/*.h',
        'platforms/linux/desktop/client/*.patch',
        'platforms/linux/desktop/*.desktop.in', 'platforms/linux/desktop/theme/*.in',
        'platforms/linux/desktop/theme/catalog.cmake', 'platforms/linux/desktop/theme/catalog.json', 'platforms/linux/desktop/theme/presets.json',
        'platforms/linux/desktop/theme/*.jpg',
        'platforms/tests/check-labels.py', 'platforms/tests/linux-options.py', 'platforms/tests/extensions.py', 'platforms/tests/local-input.py', 'platforms/tests/bench-local.py', 'platforms/tests/terminal.py', 'platforms/tests/config.py', 'platforms/tests/learning-replay.py',
        'platforms/tests/*.h', 'platforms/tests/input_client.py', 'platforms/tests/global-session.py', 'platforms/tests/session-login.py',
        'platforms/tests/session-focus.py', 'platforms/tests/desktop-session.py',
        'platforms/tests/x11-session.py',
        'platforms/tests/*.cpp', 'platforms/tests/*.m', 'platforms/tests/ibus-test.sh', 'platforms/tests/gtk-test.sh', 'platforms/tests/gtk-client.py', 'platforms/tests/direct-test.sh',
        'platforms/tests/flatpak-client.sh', 'platforms/tests/wayland-test.sh', 'platforms/tests/wayland-style.py', 'platforms/tests/check-ink.sh', 'platforms/tests/check-networks.sh',
        'platforms/tests/CheckInk.java', 'platforms/tests/CheckNetworks.java',
        'platforms/windows/CMakeLists.txt', 'platforms/windows/*.cpp', 'platforms/windows/*.h',
        'platforms/windows/*.cmd', 'platforms/windows/*.manifest', 'platforms/windows/*.rc', 'platforms/windows/*.def', 'platforms/windows/icon.py',
        'training/desktop/*.py', 'training/desktop/*.rs',
        'android/models/prediction.sha256', 'data/lm/vocab.txt',
        'android/emoji/*.tsv', 'prediction/shapes.tsv', 'prediction/hand-readings.tsv',
        'android/src/com/shurufa/ime/EditionLooks.java', 'android/src/com/shurufa/ime/PresetLooks.java',
        'android/src/com/shurufa/ime/HwCnn.java', 'android/src/com/shurufa/ime/LanguageNetwork.java',
        'android/src/com/shurufa/ime/DailyCompact.java', 'android/src/com/shurufa/ime/RecurrentNetwork.java',
        'data/lexicon.tsv', 'data/bigram.tsv', 'data/wubi.tsv', 'data/desktop.bin', 'data/spelling.bin',
        'prediction/sentence.bin', 'prediction/phone.bin', 'prediction/daily-zh.bin', 'prediction/aligned-zh.bin',
        'prediction/nine-initials.bin', 'prediction/nine-order.bin', 'prediction/nine-short.bin', 'prediction/nine-phrases.bin',
        'prediction/nine-spans.bin', 'training/spoken/nine_spans.py',
        'prediction/words.tsv',
        'prediction/context.tsv', 'prediction/official.tsv', 'prediction/spellings.tsv',
        'prediction/exclusions.txt', 'prediction/syllables.txt', 'prediction/t9.txt', 'prediction/rare.tsv', 'prediction/common.tsv', 'prediction/exact-zh.bin',
        'prediction/homophones.txt', 'training/words/common/homophones.py',
        'training/words/common/exact.py', 'training/words/common/subjects.py', 'training/words/common/build.py',
        'training/words/common/naer.tsv', 'training/words/common/collocations.tsv', 'training/words/common/cohesion.py',
        'training/words/common/initial_counts.rs', 'training/words/common/titles.py', 'training/words/common/titles.tsv',
        'training/words/common/added.txt', 'training/words/common/readings.tsv', 'training/lexicon_adjust.tsv', 'training/build_lexicon.py',
        'prediction/chat-spellings.bin', 'prediction/dialogue-zh.bin', 'prediction/fields-zh.bin', 'prediction/dialogue-next.bin', 'prediction/classics.bin', 'prediction/dialogue-split.onnx', 'prediction/frequency-zh.bin',
        'training/usage.py', 'training/usage_eval.py', 'android/models/hwcnn_chars.txt', 'android/models/hwcnn.onnx',
        'android/models/en-slots.bin', 'android/models/keys.onnx',
        'prediction/daily-en.bin', 'data/en_words.tsv', 'data/en_bigram.tsv', 'training/languages/english_pack.py',
        'training/daily/cold_cases.py', 'training/daily/overlap.rs', 'training/daily/spelling_prior.py',
        'training/daily/mandarin.py', 'training/daily/sources.py', 'training/daily/sources.tsv',
    ]
    # Keep architecture guides in the source archive, outside runtime packages.
    patterns.extend(('docs/architecture.md', 'docs/frontend-architecture.md'))
    patterns.extend('docs/' + name for name in GUIDE_FILES)
    patterns.extend('prediction/examples/' + name for name in EXAMPLES)
    patterns.extend('extensions/examples/' + name for name in EXTENSIONS)
    patterns.extend(f'android/res/mipmap-{size}/ic_launcher.png' for size in ('mdpi', 'xhdpi', 'xxxhdpi'))
    patterns.extend('platforms/apple/' + pattern for pattern in APPLE_FILES)
    yield from matches(ROOT, patterns)


def portable_guide(file, relative, files):
    """Resolve included pages after relocation and label repo-only references."""
    def link(match):
        image, title, url = match.groups()
        if url.startswith(('#', 'https://', 'http://')):
            return match[0]
        path, sep, anchor = url.partition('#')
        source = Path(posixpath.normpath((file.parent / path).as_posix()))
        if source in files:
            target = posixpath.relpath(files[source], posixpath.dirname(relative) or '.')
            return f'{image}[{title}]({target}{sep}{anchor})'
        return f'{title}（完整仓库中的 {source.relative_to(ROOT).as_posix()}）'
    return re.sub(r'(!?)\[([^]\n]+)\]\(([^)\n]+)\)', link, file.read_text(encoding='utf-8')).encode('utf-8')


def archive(dest, name, entries):
    entries = list(entries)
    files = dict(entries)
    if len(set(files.values())) != len(entries):
        raise ValueError(f'Duplicate archive path in {name}')
    if name == 'macOS':
        # Dropping a file from a signed bundle would invalidate its seal.
        contents = next(file.parent for file, rel in entries if rel == 'Prelude.app/Contents/Info.plist')
        for path in contents.rglob('*'):
            if path.is_symlink() or (path.is_file() and path not in files):
                raise ValueError(f'Unexpected macOS bundle file: {path}')
    with tempfile.TemporaryDirectory(dir=dest) as tmp:
        path = Path(tmp) / f'Prelude-{name}.zip'
        with ZipFile(path, 'w') as out:
            for file, relative in entries:
                if file.is_symlink() or not file.is_file():
                    raise FileNotFoundError(file)
                entry = ZipInfo(f'Prelude-{name}/{relative}')
                entry.create_system = 3
                # Nix hashes the executable bit. Preserve it for launchers and
                # leave scripts invoked through bash in their original mode.
                executable = (relative == 'Prelude.app/Contents/MacOS/Prelude'
                              or relative.endswith('.sh') and file.stat().st_mode & 0o111)
                entry.external_attr = (0o100755 if executable else 0o100644) << 16
                if file == GUIDE or (file.parent == GUIDE.parent and file.suffix == '.md'):
                    data = portable_guide(file, relative, files)
                else:
                    data = file.read_bytes()
                if relative.endswith('.cmd'):
                    data = data.replace(b'\r\n', b'\n').replace(b'\n', b'\r\n')
                out.writestr(entry, data, compress_type=ZIP_DEFLATED, compresslevel=6)
        with ZipFile(path) as check:
            bad = check.testzip()
            if bad:
                raise ValueError(f'Archive CRC mismatch: {bad}')
        target = dest / path.name
        path.replace(target)
    print(f'{target}  {sha256(target.read_bytes()).hexdigest()}')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--dest', type=Path, default=ROOT / 'dist/native')
    cli.add_argument('--windows', type=Path, help='Combined x64 and x86 install folder')
    cli.add_argument('--macos', type=Path, help='Built macOS input method .app with enhanced models')
    cli.add_argument('--apple', action='store_true', help='Include prepared SDK-specific Rust archives')
    cli.add_argument('--source', action='store_true', help='Portable build snapshot with local resources')
    args = cli.parse_args()
    if not (args.windows or args.macos or args.apple or args.source):
        cli.error('Select one or more archive types')
    args.dest.mkdir(parents=True, exist_ok=True)
    if args.windows:
        archive(args.dest, 'Windows', windows(args.windows))
    if args.macos:
        archive(args.dest, 'macOS', macos(args.macos))
    if args.apple:
        archive(args.dest, 'Xcode', apple())
    if args.source:
        archive(args.dest, 'Native-Source', source())
