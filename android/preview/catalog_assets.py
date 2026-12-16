"""Make repeatable offline preview catalogs. No publisher credentials or network."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import NamedTemporaryFile, TemporaryDirectory
import time
from xml.etree import ElementTree

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'training/languages'))
from catalog import inspect, items, public_der, upgrade, validate, verify


def sign_preview(doc, channel):
    now = int(time.time())
    payload = json.dumps(dict(doc, channel=channel, issued=now, expires=now+365*86400),
                         separators=(',', ':'), sort_keys=True).encode()
    with TemporaryDirectory() as temp:
        key = Path(temp)/'preview-only.pem'
        subprocess.run(['openssl', 'ecparam', '-name', 'prime256v1', '-genkey', '-noout',
                        '-out', key], check=True)
        der = public_der(key, True)
        sig = subprocess.run(['openssl', 'dgst', '-sha256', '-sign', key], input=payload,
                             capture_output=True, check=True).stdout
    envelope = dict(keyId=hashlib.sha256(der).hexdigest()[:16],
                    payload=base64.b64encode(payload).decode(), signature=base64.b64encode(sig).decode())
    return dict(public=base64.b64encode(der).decode(),
                manifest=json.dumps(envelope, separators=(',', ':')))


def load_preview(path, doc, channel):
    # The app rejects different signed envelopes at the same serial. Keep
    # the public envelope, not the temporary private key. Concurrent builds
    # select the first complete file and never replace a previous catalog.
    if not path.exists():
        record = dict(current=sign_preview(doc, channel), previous=[])
        with NamedTemporaryFile(dir=path.parent, delete=False) as f:
            f.write((json.dumps(record, separators=(',', ':'))+'\n').encode())
        try:
            os.link(f.name, path)
        except FileExistsError:
            pass
        finally:
            Path(f.name).unlink()
    if path.is_symlink() or path.stat().st_size > 256*1024:
        raise ValueError('invalid preview record')
    return json.loads(path.read_bytes())


def check_preview(record, target, doc, channel):
    """All accepted preview receipts must identify this exact set of packs."""
    if set(record) != {'current', 'previous'} or not isinstance(record['previous'], list):
        raise ValueError('invalid preview record')
    if len(record['previous']) > 8:
        raise ValueError('too many preview receipts')
    keys = {}
    current = None
    for pos, item in enumerate([record['current'], *record['previous']]):
        if set(item) != {'public', 'manifest'}:
            raise ValueError('invalid preview entry')
        public = base64.b64decode(item['public'], validate=True)
        key_id = hashlib.sha256(public).hexdigest()[:16]
        if key_id in keys or len(public) != 91:
            raise ValueError('unexpected preview key')
        (target/'manifest.json').write_bytes(item['manifest'].encode('utf-8'))
        signed = verify(target, public, allow_expired=pos > 0, channel=channel, offline_preview=True)
        if list(items(signed)) != list(items(doc)) or signed['revoked'] != doc['revoked']:
            raise ValueError('preview does not match the supplied language packs')
        if pos:
            upgrade(signed, current)
        else:
            if signed['serial'] < doc['serial']:
                raise ValueError('preview is older than the supplied catalog')
            current = signed
        keys[key_id] = base64.b64encode(public).decode('ascii')
    (target/'manifest.json').write_bytes(record['current']['manifest'].encode('utf-8'))
    return keys


def build(folder, tmp, channel, catalog=None):
    doc = json.loads((folder/'UNSIGNED.json').read_bytes())
    validate(doc, None, channel=doc['channel'])
    target = tmp/'assets/languages'
    target.mkdir()
    manifest = ElementTree.parse(tmp/'AndroidManifest.xml').getroot()
    version = int(manifest.attrib['{http://schemas.android.com/apk/res/android}versionCode'])
    for item in items(doc):
        if item['minApp'] > version:
            raise ValueError('newer app required')
        path = folder/(item['sha256']+'.plp')
        inspect(path, item, offline_preview=True)
        shutil.copyfile(path, target/path.name)
    path = catalog or folder/('preview-'+channel+'.json')
    keys = check_preview(load_preview(path, doc, channel), target, doc, channel)
    src = tmp/'gen/com/shurufa/ime'
    literals = ','.join('{"%s","%s"}' % kv for kv in keys.items())
    (src/'PreviewCatalog.java').write_text(
        'package com.shurufa.ime;\nfinal class PreviewCatalog {\n'
        '    static final String[][] KEYS={'+literals+'};\n}\n')
    shutil.copyfile(Path(__file__).with_name('LanguageSource.java'), src/'LanguageSource.java')


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('folder', type=Path)
    p.add_argument('tmp', type=Path)
    p.add_argument('channel', choices=['beta', 'stable'])
    p.add_argument('--catalog', type=Path, help='public envelope shared by repeat builds of the same packs')
    a = p.parse_args()
    build(a.folder, a.tmp, a.channel, a.catalog)
