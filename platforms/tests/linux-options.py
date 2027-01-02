#!/usr/bin/env python3
"""Exercise Linux host selection with real fresh and reused CMake caches.

The small project includes the production resolver and DEB preload before any
SDK lookup. A terminal-only machine can therefore check even the desktop cases.
"""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile


LINUX = Path(__file__).resolve().parents[1] / 'linux'
PROBE = '''cmake_minimum_required(VERSION 3.20)
project(PreludeOptions NONE)
include("${LINUX_DIR}/options.cmake")
get_cmake_property(keys VARIABLES)
list(REMOVE_DUPLICATES keys)
list(FILTER keys INCLUDE REGEX "^PRELUDE_")
file(WRITE "${CMAKE_BINARY_DIR}/active" "")
foreach(key IN LISTS keys)
  if(key MATCHES "^PRELUDE_(.+)$" AND ${key})
    file(APPEND "${CMAKE_BINARY_DIR}/active" "${CMAKE_MATCH_1}\\n")
  endif()
endforeach()
'''
LOCAL = {'LOCAL'}
CLIENT = LOCAL | {'NEEDS_CLIENT'}
HOST = CLIENT | {'GLOBAL', 'WAYLAND', 'X11', 'GNOME'}
DIRECT = CLIENT | {'DIRECT', 'DIRECT_QT', 'DIRECT_GTK3', 'DIRECT_GTK4'}
SESSION = HOST | DIRECT | {'SESSION'}


def check_project(build, expected, context):
    """Check the real CMake installation plan and generated client paths."""
    folder = build / 'linux'
    mapping = {'LOCAL': 'local', 'GLOBAL': 'session', 'NEEDS_CLIENT': 'direct',
               'FCITX5': 'fcitx5', 'IBUS': 'ibus', 'IBUS_CLIENT': 'ibus-client', 'DESKTOP': 'compat'}
    wanted = {'tools', 'data'} | {item for key, item in mapping.items() if key in expected}
    actual = set((folder / 'install-components.txt').read_text().splitlines())
    # A previous configure can leave an inactive desktop plan on disk.
    gui = '/desktop/cmake_install.cmake' in (folder / 'cmake_install.cmake').read_text()
    if gui:
        wanted.add('gui')
    assert actual == wanted, (context, actual, wanted)
    if 'SETTINGS_GUI' in expected:
        assert gui, context
    if gui:
        install = (folder / 'desktop/cmake_install.cmake').read_text()
        assert ('/prelude/compat/fcitx5/themes' in install) == ('compat' in actual), context
    if 'direct' in actual:
        clients = (folder / 'direct/toolkits.sh').read_text()
        for name, marker in [('QT', '/qt6'), ('QT5', '/qt5'), ('GTK3', 'GTK_IM_MODULE_FILE'),
                             ('GTK4', 'GTK_PATH')]:
            assert (marker in clients) == (f'DIRECT_{name}' in expected), (context, name, clients)
    if 'session' in actual:
        install = (folder / 'global/cmake_install.cmake').read_text()
        for key, marker in [('SYSTEM_LOGIN', 'xdg/autostart'), ('WAYLAND', 'org.wenxian.Prelude.Wayland.desktop')]:
            assert (marker in install) == (key in expected), (context, key)
        for alias in ('prelude-x11', 'prelude-wayland'):
            assert alias not in install, (context, alias)


def test(root, cmake, generator, native):
    if not native:
        (root / 'CMakeLists.txt').write_text(PROBE)
    count = 0

    def check(expected, *, reuse=None, prefix='/opt/prelude', deb=False, error=None, **options):
        nonlocal count
        count += 1
        build = root / (reuse or str(count))
        env = {k: v for k, v in os.environ.items() if not k.startswith('PRELUDE_')}
        command = [cmake, '-S', LINUX.parent if native else root, '-B', build,
                   '-DBUILD_TESTING=OFF' if native else f'-DLINUX_DIR={LINUX}',
                   f'-DCMAKE_INSTALL_PREFIX={prefix}']
        if generator:
            command.extend(['-G', generator])
        if deb:
            command.extend(['-C', LINUX / 'deb-options.cmake'])
            env.update({f'PRELUDE_{k}': v for k, v in options.items()})
        else:
            command.extend(f'-DPRELUDE_{k}={v}' for k, v in options.items())
        result = subprocess.run(command, env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        context = (count, reuse, options, deb, result.stdout)
        if error:
            assert result.returncode and error in result.stdout, context
            return
        assert result.returncode == 0, context
        if native:
            check_project(build, expected, context)
            return
        actual = set((build / 'active').read_text().splitlines())
        assert actual == expected, (context, 'unexpected', actual - expected, 'missing', expected - actual)

    for deb in (False, True):
        check(SESSION, deb=deb)
        check(LOCAL, SESSION='OFF', deb=deb)
        check(LOCAL | {'LOCAL_ONLY'}, LOCAL_ONLY='ON', DIRECT_QT5='ON', IBUS='ON', deb=deb)
        check({'FCITX5'}, FCITX5='ON', deb=deb)
        check({'IBUS'}, IBUS='ON', LOCAL='OFF', deb=deb)
        check({'IBUS', 'SETTINGS_GUI'}, IBUS='ON', SETTINGS_GUI='ON', deb=deb)
        check(SESSION | {'IBUS'}, SESSION='ON', IBUS='ON', deb=deb)
        check(HOST, GLOBAL='ON', deb=deb)
        check(CLIENT | {'GLOBAL', 'X11'}, X11='ON', deb=deb)
        for key in ('DIRECT_QT', 'DIRECT_QT5', 'DIRECT_GTK3', 'DIRECT_GTK4', 'IBUS_CLIENT'):
            check(CLIENT | {key}, deb=deb, **{key: 'ON'})
    check(SESSION, LOCAL_ONLY='AUTO', DIRECT_QT5='AUTO', IBUS_CLIENT='AUTO')
    check(LOCAL, GLOBAL='OFF')
    check(LOCAL | {'FCITX5'}, LOCAL='ON', FCITX5='ON')
    check(DIRECT - {'DIRECT_QT'}, DIRECT='ON', DIRECT_QT='OFF')
    check(CLIENT | {'IBUS', 'IBUS_CLIENT'}, IBUS='ON', IBUS_CLIENT='ON')
    check({'FCITX5', 'IBUS'}, GLOBAL='OFF', deb=True)
    check(LOCAL, GLOBAL='OFF', SESSION='OFF', deb=True)
    check(CLIENT | {'DIRECT_QT5'}, GLOBAL='OFF', DIRECT_QT5='ON', deb=True)
    check(LOCAL, FCITX5='OFF', IBUS='OFF', DESKTOP='OFF', SETTINGS_GUI='OFF')
    check(None, LOCAL='OFF', DIRECT_QT='ON', error='require PRELUDE_LOCAL')
    check(None, SESSION='typo', deb=True, error='PRELUDE_SESSION expects')

    check(SESSION, reuse='switch')
    check(LOCAL, reuse='switch', SESSION='OFF')
    check({'IBUS'}, reuse='switch', LOCAL='OFF', IBUS='ON')
    check(SESSION | {'IBUS'}, reuse='switch', LOCAL='AUTO', SESSION='ON')
    check(SESSION, reuse='switch', IBUS='OFF', SESSION='AUTO', SETTINGS_GUI='OFF')
    check(SESSION, reuse='switch')
    check(LOCAL, reuse='switch', GLOBAL='OFF')

    # Even explicit choices equal to today's defaults survive the next profile.
    check(SESSION - {'GNOME'}, reuse='pinned', SESSION='ON', GNOME='OFF', **{'DIRECT_QT:BOOL': 'ON'})
    check(CLIENT | {'DIRECT_QT'}, reuse='pinned', SESSION='OFF')
    check(LOCAL | {'LOCAL_ONLY'}, reuse='pinned', LOCAL_ONLY='ON')
    check(SESSION - {'GNOME'}, reuse='pinned', LOCAL_ONLY='OFF', SESSION='ON')
    check(SESSION, reuse='pinned', GNOME='AUTO')
    check(SESSION | {'SYSTEM_LOGIN'}, reuse='prefix', prefix='/usr')
    check(SESSION, reuse='prefix')
    check(SESSION, reuse='prefix', prefix='/usr', SYSTEM_LOGIN='OFF')
    check(SESSION, reuse='prefix', prefix='/usr')
    check(SESSION | {'SYSTEM_LOGIN'}, reuse='prefix', SYSTEM_LOGIN='ON')
    check(LOCAL, reuse='prefix', SESSION='OFF')
    check(SESSION | {'SYSTEM_LOGIN'}, reuse='prefix', SESSION='AUTO')
    print(f'{count} Linux configurations passed')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--cmake', default='cmake')
    parser.add_argument('--generator')
    parser.add_argument('--native', action='store_true',
                        help='configure the full project (requires the Linux development libraries)')
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix='prelude-options-') as tmp:
        test(Path(tmp), args.cmake, args.generator, args.native)
