#!/usr/bin/env python3
"""Create or verify an immutable Prelude interest channel snapshot. Never contacts the server."""
import argparse
import base64
import json
from pathlib import Path
import re
import subprocess
import tempfile
import time

from domain import Lexicons, SLUG, MAX_VERSION, digest, number, parse, require
from stage_android import compile_feed, HEADER, BUNDLES, MAX_CATALOG, MAX_PACK

FORMAT = 'PreludeInterests1'
HEX = re.compile('[0-9a-f]{64}')


def public_der(key, private=False):
    cmd = ['openssl', 'pkey', '-in', key, '-pubout', '-outform', 'DER']
    if not private:
        cmd.append('-pubin')
    public = subprocess.run(cmd, check=True, capture_output=True).stdout
    require(len(public) == 91 and public.startswith(bytes.fromhex('3059301306072a8648ce3d020106082a8648ce3d030107')),
            'expected a P-256 key')
    return public


def compact(doc):
    return json.dumps(doc, sort_keys=True, separators=(',', ':')).encode('ascii')


def sign(doc, key):
    raw = compact(doc)
    signature = subprocess.run(['openssl', 'dgst', '-sha256', '-sign', key], input=raw,
                               check=True, capture_output=True).stdout
    return compact(dict(keyId=digest(public_der(key, True))[:16],
                        payload=base64.b64encode(raw).decode(), signature=base64.b64encode(signature).decode()))


def verify_envelope(raw, public, channel, now):
    require(0 < len(raw) <= 32768, 'manifest size')
    env = json.loads(raw)
    require(set(env) == {'keyId', 'payload', 'signature'} and env['keyId'] == digest(public)[:16], 'key id')
    message = base64.b64decode(env['payload'], validate=True)
    with tempfile.TemporaryDirectory() as tmp:
        key, sig = Path(tmp) / 'key.der', Path(tmp) / 'signature'
        key.write_bytes(public)
        sig.write_bytes(base64.b64decode(env['signature'], validate=True))
        result = subprocess.run(['openssl', 'dgst', '-sha256', '-keyform', 'DER', '-verify', key,
                                 '-signature', sig], input=message, capture_output=True)
        require(result.returncode == 0, 'signature mismatch')
    doc = json.loads(message)
    require(compact(doc) == message and doc['format'] == FORMAT and doc['channel'] == channel
            and channel in ('beta', 'stable'), 'manifest or channel')
    require(all(type(doc[k]) is int for k in ('issued', 'expires', 'serial', 'minApp', 'size'))
            and 0 < doc['serial'] <= MAX_VERSION and 0 < doc['minApp'] <= MAX_VERSION
            and 0 < doc['size'] <= MAX_CATALOG and HEX.fullmatch(doc['sha256'])
            and doc['issued'] > 0 and 0 < doc['expires']-doc['issued'] <= 366*86400, 'manifest fields')
    require(now is None or doc['issued']-86400 <= now < doc['expires'], 'expired or future manifest')
    require(isinstance(doc['revoked'], list) and len(doc['revoked']) <= 400
            and all(HEX.fullmatch(x) for x in doc['revoked']), 'revocations')
    return doc


def entries(doc, index):
    require(len(index) == doc['size'] and digest(index) == doc['sha256'] and index.endswith(b'\n')
            and not any(c in index for c in (b'\r', b'\0')), 'catalog mismatch')
    lines = index.decode('utf8').split('\n')[:-1]
    require(lines[0] == HEADER and lines.count(BUNDLES) == 1, 'catalog header')
    border = lines.index(BUNDLES)
    result = {}
    for line in lines[1:border]:
        fields = line.split('\t')
        require(len(fields) == 10 and all(fields) and len(line) <= 2048, 'catalog row')
        key, version, count, size, sha, examples = fields[0], *fields[5:]
        require(SLUG.fullmatch(key) and len(key) <= 64 and key not in result and HEX.fullmatch(sha)
                and sha not in doc['revoked'], 'pack id or digest')
        result[key] = dict(version=number(version, MAX_VERSION), count=number(count, 5000),
                           size=number(size, MAX_PACK), sha256=sha, examples=examples)
    require(0 < len(result) <= 512 and sum(v['count'] for v in result.values()) <= 100000
            and sum(v['size'] for v in result.values()) <= 8*1024*1024, 'catalog limits')
    seen = set(result)
    for line in lines[border+1:]:
        key, title, members = line.split('\t')
        ids = members.split(' ')
        require(SLUG.fullmatch(key) and len(key) <= 64 and key not in seen and title
                and len(ids) == len(set(ids)) >= 2 and set(ids) <= result.keys(), 'bundle')
        seen.add(key)
    return result


def validate_file(key, item, raw):
    require(len(raw) == item['size'] and digest(raw) == item['sha256'], 'pack mismatch')
    head, _, tail = raw.partition(b'\n')
    magic, name, length = head.decode('ascii').split('\t')
    cut = number(length, MAX_PACK)
    require(magic == 'PreludeInterest1' and name == key and cut <= len(tail), 'pack header')
    version, words = parse(tail[:cut])
    require(version == item['version'] and len(words) == item['count']
            and '|'.join(w + ':' + r for w, r, _ in words[:3]) == item['examples'], 'pack metadata')
    available = {w for w, _, _ in words}
    require(raw.endswith(b'\n') and not any(c in tail for c in (b'\r', b'\0')), 'pack line endings')
    for line in tail[cut:].decode('utf8').split('\n')[:-1]:
        word, note = line.split('\t')
        require(word in available and 0 < len(note) <= 512, 'definition')
        available.remove(word)


def read(path, limit):
    require(not path.is_symlink() and path.is_file() and path.stat().st_size <= limit, 'unexpected file ' + path.name)
    return path.read_bytes()


def verify(folder, public, channel='beta', allow_expired=False):
    doc = verify_envelope(read(folder/'manifest.json', 32768), public, channel,
                          None if allow_expired else int(time.time()))
    items = entries(doc, read(folder/(doc['sha256']+'.catalog'), doc['size']))
    for key, item in items.items():
        validate_file(key, item, read(folder/(item['sha256']+'.pdi'), item['size']))
    return doc, items


def upgrade(old, new):
    previous, before = old
    current, after = new
    require(current['channel'] == previous['channel'] and current['serial'] > previous['serial']
            and set(previous['revoked']) <= set(current['revoked']), 'rollback or wrong channel')
    for key, item in before.items():
        if key not in after:
            continue
        next_item = after[key]
        require(next_item['version'] > item['version'] or next_item == item, 'bump version of ' + key)


def build(folder, lib, key, channel, serial, min_app, days=180, revoked=(), previous=None):
    public = public_der(key, True)
    index, files = compile_feed(lib)
    now = int(time.time())
    old = verify(previous, public, channel, True) if previous else None
    revoked = set(revoked) | (set(old[0]['revoked']) if old else set())
    doc = dict(format=FORMAT, channel=channel, serial=serial, issued=now, expires=now+days*86400,
               minApp=min_app, size=len(index), sha256=digest(index), revoked=sorted(revoked))
    envelope = sign(doc, key)
    verify_envelope(envelope, public, channel, now)
    items = entries(doc, index)
    if old:
        upgrade(old, (doc, items))
    for name, item in items.items():
        validate_file(name, item, files[item['sha256']+'.pdi'])
    folder.parent.mkdir(parents=True, exist_ok=True)
    require(not folder.exists(), 'use a new destination')
    with tempfile.TemporaryDirectory(dir=folder.parent) as scratch:
        dest = Path(scratch) / 'snapshot'
        dest.mkdir()
        for name, data in files.items():
            (dest/name).write_bytes(data)
        (dest/(digest(index)+'.catalog')).write_bytes(index)
        (dest/'manifest.json').write_bytes(envelope)
        verify(dest, public, channel)
        dest.rename(folder)
    return doc


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('folder', type=Path)
    p.add_argument('--channel', choices=('beta', 'stable'), default='beta')
    mode = p.add_mutually_exclusive_group(required=True)
    mode.add_argument('--sign', type=Path, help='P-256 private key for a new snapshot')
    mode.add_argument('--verify', type=Path, help='public key for an existing snapshot')
    p.add_argument('--previous', type=Path)
    p.add_argument('--serial', type=int, default=1)
    p.add_argument('--days', type=int, default=180)
    p.add_argument('--min-app', type=int, default=62)
    p.add_argument('--revoke', action='append', default=[])
    args = p.parse_args()
    if args.sign:
        require(args.serial == 1 or args.previous, 'specify --previous when updating a channel')
        build(args.folder, Lexicons(), args.sign, args.channel, args.serial, args.min_app,
              args.days, args.revoke, args.previous)
    public = public_der(args.sign or args.verify, bool(args.sign))
    doc, items = verify(args.folder, public, args.channel)
    if args.previous:
        upgrade(verify(args.previous, public, args.channel, True), (doc, items))
    print(args.channel, 'serial', doc['serial'], len(items), 'packs,', doc['size'], 'catalog bytes,',
          sum(item['size'] for item in items.values()), 'content bytes')


if __name__ == '__main__':
    main()
