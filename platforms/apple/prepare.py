#!/usr/bin/env python3
"""Stage the archives and read-only data consumed by Prelude.xcodeproj."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
OUT = HERE / 'Generated'
TARGETS = {
    'macosx': [('arm64', 'aarch64-apple-darwin'), ('x86_64', 'x86_64-apple-darwin')],
    'iphoneos': [('arm64', 'aarch64-apple-ios')],
    'iphonesimulator': [('arm64', 'aarch64-apple-ios-sim'), ('x86_64', 'x86_64-apple-ios')],
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('platform', nargs='?', choices=['all', 'macos', 'ios', 'simulator'], default='all')
    parser.add_argument('--data', type=Path, default=ROOT / 'data')
    parser.add_argument('--light', action='store_true', help='Use WX01 and no word model')
    args = parser.parse_args()
    mac = args.platform in ('all', 'macos')
    ios = args.platform != 'macos'
    sdks = (['macosx'] if mac else []) + (['iphonesimulator'] if ios else [])
    if args.platform in ('all', 'ios'):
        sdks.append('iphoneos')
    (OUT / 'include').mkdir(parents=True, exist_ok=True)
    for header in ('prelude.h', 'prelude_platform.h', 'prelude_colors.h', 'prelude_style.h', 'prelude_art.h', 'prelude_presets.h', 'prelude_preset_data.h', 'prelude_modes.h', 'prelude_settings.h', 'prelude_card.h'):
        shutil.copyfile(ROOT / 'engine/include' / header, OUT / 'include' / header)
    env = dict(os.environ, MACOSX_DEPLOYMENT_TARGET='12.0', IPHONEOS_DEPLOYMENT_TARGET='15.0')
    # The shared loader verifies local receipts. Build the library only,
    # never the command-line downloader, for Apple embedded targets.
    for sdk in sdks:
        for arch, triple in TARGETS[sdk]:
            dest = OUT / sdk / arch
            dest.mkdir(parents=True, exist_ok=True)
            print(f'{sdk}: {triple}', flush=True)
            target = OUT / 'cargo'
            subprocess.run(['cargo', 'build', '--locked', '--release', '--lib',
                            '--target', triple, '--target-dir', target,
                            '--manifest-path', HERE.parent / 'Cargo.toml'], check=True, env=env)
            with tempfile.TemporaryDirectory(dir=dest) as tmp:
                archive = Path(tmp) / 'libprelude.a'
                shutil.copyfile(target / triple / 'release/libprelude_platform.a', archive)
                archive.replace(dest / archive.name)
    for family in (['macosx'] if mac else []) + (['ios'] if ios else []):
        cmd = [sys.executable, HERE.parent / 'prepare.py', OUT / family / 'data', '--data', args.data]
        desktop = args.data / 'desktop.bin'
        spelling = args.data / 'spelling.bin'
        if family == 'ios':
            cmd.append('--nine')
            if not args.light:
                cmd.append('--phone')
        else:
            cmd.append('--utilities')
        if family == 'macosx' and not args.light and desktop.exists():
            cmd += ['--desktop', desktop]
        if not args.light and ('--desktop' in cmd or '--phone' in cmd) and spelling.exists():
            cmd += ['--spelling', spelling]
        subprocess.run(cmd, check=True)
    if mac:
        subprocess.run([sys.executable, HERE.parent / 'appearance.py', '--backdrops',
                        OUT / 'macosx/data/preview'], check=True)
        shutil.copyfile(ROOT / 'android/res/mipmap-xxxhdpi/ic_launcher.png', OUT / 'Prelude.png')


if __name__ == '__main__':
    main()
