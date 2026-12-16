#!/usr/bin/env python3
"""Package and sign one independent language channel, reusing tested bytes on promotion."""
import argparse
import base64
import gzip
import hashlib
import io
import json
import shutil
import struct
import subprocess
import time
from pathlib import Path

from prepare import ROOT, LANGS

from catalog import PARTS, LIMIT, code_ok, inspect, items, public_der, validate, verify, upgrade


def pack(directory, code, version):
    if code == "en":
        import english_pack
        return english_pack.pack(directory, version)
    layout = "".join(row + "\n" for row in (ROOT / 'layouts.tsv').read_text().splitlines()
                     if row.startswith(code + "\t"))
    if layout:
        (directory / "layout.tsv").write_text(layout, encoding="utf-8")
    elif not (directory / "layout.tsv").is_file():
        raise ValueError("new keyboard requires layout.tsv")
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
    if len(buf.getvalue()) > LIMIT:
        raise ValueError("pack too large")
    return buf.getvalue()


def build(args):
    if args.out.exists() and list(args.out.iterdir()):
        raise ValueError("choose an empty output directory")
    if min(args.serial, args.version) < 1 or max(args.serial, args.version) >= 2**31:
        raise ValueError("invalid version")
    if not 1 <= args.days <= 365:
        raise ValueError("invalid expiry")
    if args.catalog_only and (not args.previous or args.code):
        raise ValueError("catalog-only requires --previous and no --code")
    if args.min_app < 53:
        raise ValueError("language packs require Prelude 0.1.52 or later")
    codes = [] if args.catalog_only else args.code or list(LANGS)
    if len(set(codes)) != len(codes) or not all(code_ok(code) or code == "en" for code in codes):
        raise ValueError("invalid or repeated language")
    if args.previous and not args.key:
        raise ValueError("an incremental release requires the signing key")
    channel = getattr(args, "channel", "beta")
    promote = getattr(args, "from_beta", None)
    public = public_der(args.key, True) if args.key else None
    old = verify(args.previous, public, allow_expired=True, channel=channel) if args.previous else None
    if promote and (channel != "stable" or not public or args.code or args.catalog_only):
        raise ValueError("promotion takes a complete signed beta snapshot")
    tested = verify(promote, public, channel="beta") if promote else None
    revoked = set(args.revoke)
    entries = {}
    blobs = {}
    if old:
        revoked.update(old["revoked"])
        for item in items(old):
            if item["sha256"] not in revoked:
                entries[item["code"]] = item
    if tested:
        revoked.update(tested["revoked"])
        for item in items(tested):
            if item["sha256"] in revoked:
                raise ValueError("cannot promote a revoked pack")
            entries[item["code"]] = dict(item, minApp=max(item["minApp"], args.min_app))
            blobs[item["sha256"]] = (promote / (item["sha256"] + ".plp")).read_bytes()
        codes = []
    for code in codes:
        blob = pack(args.work / code / "pack", code, args.version)
        sha = hashlib.sha256(blob).hexdigest()
        entries[code] = dict(code=code, version=args.version, minApp=args.min_app, size=len(blob), sha256=sha)
        blobs[sha] = blob
    issued = int(time.time())
    data = dict(format="PreludeLanguages1", channel=channel, serial=args.serial, issued=issued,
                expires=issued+86400*args.days, packs=[v for k,v in entries.items() if k!="en"], revoked=sorted(revoked))
    if "en" in entries:
        data["english"] = entries["en"]
    validate(data, issued, channel)
    if old:
        upgrade(old, data)
    args.out.mkdir(parents=True, exist_ok=True)
    for item in entries.values():
        sha = item["sha256"]
        path = args.out / (sha + ".plp")
        if sha in blobs:
            path.write_bytes(blobs[sha])
        else:
            shutil.copyfile(args.previous / path.name, path)
        inspect(path, item)
    payload = json.dumps(data, separators=(',', ':'), sort_keys=True).encode()
    if not args.key:
        (args.out / 'UNSIGNED.json').write_bytes(payload)
        return data
    # The private signing key stays on the publisher device.
    signature = subprocess.run(["openssl", "dgst", "-sha256", "-sign", args.key],
                               input=payload, capture_output=True, check=True).stdout
    envelope = dict(keyId=hashlib.sha256(public).hexdigest()[:16], payload=base64.b64encode(payload).decode(),
                    signature=base64.b64encode(signature).decode())
    raw = json.dumps(envelope, separators=(",", ":")).encode()
    if len(raw) > 32768:
        raise ValueError("manifest too large")
    (args.out / "manifest.json").write_bytes(raw)
    return verify(args.out, public, channel=channel)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("work", type=Path)
    p.add_argument("out", type=Path)
    p.add_argument("--version", type=int, required=True)
    p.add_argument("--serial", type=int, required=True)
    p.add_argument("--key", type=Path)
    p.add_argument("--channel", choices=("beta", "stable"), default="beta")
    p.add_argument("--from-beta", type=Path, help="Promote the verified files of an entire beta catalog")
    p.add_argument("--days", type=int, default=180)
    p.add_argument("--min-app", type=int, default=53)
    p.add_argument("--code", action="append", help="Repack only these codes (repeatable, default: first seven)")
    p.add_argument("--catalog-only", action="store_true", help="Refresh expiry or revoke packs without repacking")
    p.add_argument("--previous", type=Path, help="Verified release to preserve all untouched languages")
    p.add_argument("--revoke", default=[], action='append')
    for entry in items(build(p.parse_args())):
        print(entry["code"], entry["size"], entry["sha256"])
