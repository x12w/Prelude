"""Generate disposable signed catalogs, never using publisher credentials."""
import base64
from pathlib import Path
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[3]/'training/words/domains'))
from domain import Lexicons, digest
from interest_feed import build, public_der, sign, verify
from stage_android import stage
from locale_feed import compile_locales, revisions


def earlier_locales():
    # An older multilingual release includes en-party and en-lol, but not
    # en-valorant. The same partial catalog drives the JVM and device tests.
    prior = revisions()
    prior['en-party'] -= 1
    index, bodies = compile_locales(versions=prior)
    lines = index.splitlines(keepends=True)
    # The newer seed also regroups three already signed German packs.
    known = {b'en-party', b'en-lol', b'de-zocken', b'de-stream', b'de-chat'}
    rows = [row for row in lines if row.split(b'\t',1)[0] in known]
    files = {row.split(b'\t')[8].decode()+'.pdi' for row in rows}
    early = lines[0]+b''.join(rows)+b'id\ttitle\tmembers\n'
    return early, {n:bodies[n] for n in files}


def fixtures(out, preview_channel=None):
    lib = Lexicons()
    with tempfile.TemporaryDirectory() as temp:
        key = Path(temp)/'test.pem'
        subprocess.run(['openssl', 'ecparam', '-name', 'prime256v1', '-genkey', '-noout', '-out', key], check=True)
        public = public_der(key, True)
        encoded = base64.b64encode(public).decode()
        if preview_channel:
            # Used only by the isolated offline preview. Release builds never call this file.
            early = out/'assets/fixture-early'
            build(early, lib, key, preview_channel, 1, 62, locales=earlier_locales())
            build(out/'assets/fixture', lib, key, preview_channel, 2, 62, previous=early, locales=True)
            (out/'gen/InterestSource.java').write_text('''package com.shurufa.ime;
import android.content.Context;
import java.io.IOException;
import java.io.InputStream;
final class InterestSource {
    static final String[][] KEYS={{"%s","%s"}};
    static boolean available() { return true; }
    static byte[] read(Context app,String name,int limit) throws IOException {
        boolean early=app.getSharedPreferences("fixture",0).getBoolean("earlier",false);
        try (InputStream in=app.getAssets().open((early ? "fixture-early/" : "fixture/")+name)) {
            byte[] content=WordPack.readBytes(in);
            if (content.length>limit) throw new IOException();
            return content;
        }
    }
}
''' % (digest(public)[:16], encoded), encoding='utf8')
            return
        stage(out/'assets/interests')
        (out/'public').write_text(digest(public)[:16]+'\n'+encoded+'\n', encoding='ascii')
        for bundle in lib.bundles:
            (out/'reference'/(bundle+'.tsv')).write_bytes(lib.merge([bundle]))
        first = build(out/'v1', lib, key, 'beta', 1, 62)
        latest = build(out/'locales', lib, key, 'beta', 2, 62, previous=out/'v1', locales=True)
        current = verify(out/'locales', public)[1]
        # App upgrade before the new server catalog goes live. The older
        # signed index has a previous en-party revision and no en-valorant.
        seed = out/'upgrade-assets/interests'
        seed.mkdir(parents=True)
        for name, field in (('catalog', 'sha256'), ('locales', 'localesSha256')):
            (seed/(name+'.tsv')).write_bytes((out/'locales'/(latest[field]+'.catalog')).read_bytes())
        build(out/'early', lib, key, 'beta', 1, 62, locales=earlier_locales())
        from collections import Counter
        from library import table
        kinds = Counter(r['type'] for r in table('terms'))
        (out/'reference'/'shortcuts').write_text(f"{kinds['form']} {kinds['phrase']}", encoding='ascii')
        versions = revisions()
        for pack in ('en-gbcraft', 'fr-groupe', 'zh-sf'):
            versions[pack] = current[pack]['version'] + 1
        build(out/'regional', lib, key, 'beta', 3, 62, revoked=[current['zh-sf']['sha256']],
              previous=out/'locales', locales=compile_locales(versions=versions))
        name = 'naruto-memes'
        previous_version = lib.catalog[name]['version']
        lib.catalog[name]['version'] = previous_version + 1
        old = lib.entries[name][0]
        lib.entries[name][0] = (old[0], old[1], 95)
        lib.notes[name, old[0]] = '测试新版释义'
        build(out/'v2', lib, key, 'beta', 2, 62, previous=out/'v1')
        other = 'detective'
        lib.catalog[other]['version'] += 1
        next_doc = build(out/'v3', lib, key, 'beta', 3, 62, previous=out/'v2')
        old_items = verify(out/'v1', public)[1]
        now = int(time.time())
        for label, doc in {
                'expired': dict(first, issued=now-400, expires=now-2),
                'future': dict(first, issued=now+864000),
                'stable': dict(first, channel='stable'),
                'foreign': dict(first, format='PreludeLanguages1'),
                'incompatible': dict(first, minApp=9999),
                'fork': dict(first, expires=first['expires']-1),
                'rollback': dict(first, serial=4),
                'revoke': dict(next_doc, serial=4, revoked=[old_items[other]['sha256']])
        }.items():
            (out/(label+'.json')).write_bytes(sign(doc, key))
        lib.catalog[name]['version'] = previous_version
        build(out/'equivocation', lib, key, 'beta', 2, 62)


if __name__ == '__main__':
    fixtures(Path(sys.argv[1]), sys.argv[2] if len(sys.argv) > 2 else None)
