#!/usr/bin/env python3
"""Deterministically package data, optionally sign the independent beta catalog."""
import argparse
import base64
import gzip
import hashlib
import io
import json
import struct
import subprocess
import time
from pathlib import Path

from prepare import ROOT, LANGS

PARTS = {
    'layout.tsv': 4096, 'alphabet.txt': 256, 'words.tsv': 3 << 20, 'pairs.tsv': 2 << 20,
    'emoji.tsv': 768 << 10, 'words.bin': 1 << 20, 'keys.bin': 64 << 10, 'NOTICE.txt': 192 << 10
}


def pack(directory, code, version):
    layout = "".join(row + "\n" for row in (ROOT / 'layouts.tsv').read_text().splitlines()
                     if row.startswith(code + "\t"))
    (directory / "layout.tsv").write_text(layout, encoding="utf-8")
    buf = io.BytesIO()
    with gzip.GzipFile(fileobj=buf, mode='wb', compresslevel=9, mtime=0, filename="") as stream:
        stream.write(struct.pack(">4sIB", b'PLP1', version, len(code)))
        stream.write(code.encode('ascii'))
        for name, limit in PARTS.items():
            data = (directory / name).read_bytes()
            if not 0 < len(data) <= limit:
                raise ValueError(f'invalid length: {name}')
            stream.write(struct.pack(">I", len(data)))
            stream.write(data)
    if len(buf.getvalue()) > 5 << 20:
        raise ValueError("pack too large")
    return buf.getvalue()


def build(args):
    if args.out.exists() and list(args.out.iterdir()):
        raise ValueError("choose an empty output directory")
    if min(args.serial, args.version) < 1 or max(args.serial, args.version) >= 2**31:
        raise ValueError("invalid version")
    if not 1 <= args.days <= 365:
        raise ValueError("invalid expiry")
    args.out.mkdir(parents=True, exist_ok=True)
    entries = []
    for code in LANGS:
        blob = pack(args.work / code / "pack", code, args.version)
        sha = hashlib.sha256(blob).hexdigest()
        entries.append(dict(code=code, version=args.version, minApp=53, size=len(blob), sha256=sha))
        (args.out / (sha + ".plp")).write_bytes(blob)
        print(code, len(blob), sha)
    issued = int(time.time())
    data = dict(format="PreludeLanguages1", channel="beta", serial=args.serial, issued=issued,
                expires=issued+86400*args.days, packs=entries, revoked=args.revoke)
    if any(row['sha256'] in args.revoke for row in entries):
        raise ValueError("revoked package")
    payload = json.dumps(data, separators=(',', ':'), sort_keys=True).encode()
    if not args.key:
        (args.out / 'UNSIGNED.json').write_bytes(payload)
        return
    public = subprocess.check_output(["openssl", "pkey", "-in", args.key, "-pubout", "-outform", "DER"])
    signature = subprocess.run(["openssl", "dgst", "-sha256", "-sign", args.key],
                               input=payload, capture_output=True, check=True).stdout
    envelope = dict(keyId=hashlib.sha256(public).hexdigest()[:16], payload=base64.b64encode(payload).decode(),
                    signature=base64.b64encode(signature).decode())
    raw = json.dumps(envelope, separators=(",", ":")).encode()
    if len(raw) > 32768:
        raise ValueError("manifest too large")
    (args.out / "manifest.json").write_bytes(raw)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("work", type=Path)
    p.add_argument("out", type=Path)
    p.add_argument("--version", type=int, required=True)
    p.add_argument("--serial", type=int, required=True)
    p.add_argument("--key", type=Path)
    p.add_argument("--days", type=int, default=180)
    p.add_argument("--revoke", default=[], action='append')
    build(p.parse_args())
