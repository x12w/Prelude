#!/usr/bin/env python3
"""Verify one expected channel and every file referenced by its signed catalog."""
import argparse
import base64
import gzip
import hashlib
import json
import re
import struct
import subprocess
import tempfile
import time
from pathlib import Path

PARTS = {
    'layout.tsv': 4096, 'alphabet.txt': 256, 'words.tsv': 3 << 20, 'pairs.tsv': 2 << 20,
    'emoji.tsv': 768 << 10, 'words.bin': 1 << 20, 'keys.bin': 64 << 10, 'NOTICE.txt': 192 << 10
}
LIMIT = 5 << 20


def code_ok(code):
    return isinstance(code, str) and re.fullmatch("[a-z]{2,3}", code) and code not in ("zh", "en")


def digest_ok(value):
    return isinstance(value, str) and re.fullmatch("[a-f0-9]{64}", value)


def public_der(key, private=False):
    command = ["openssl", "pkey", "-in", key, "-pubout", "-outform", "DER"]
    if not private:
        command.append("-pubin")
    return subprocess.run(command, check=True, capture_output=True).stdout


def validate(doc, now, channel="beta"):
    if channel not in ("stable", "beta") or doc["format"] != "PreludeLanguages1" or doc["channel"] != channel:
        raise ValueError("wrong channel or format")
    if any(type(doc[k]) is not int for k in ("serial", "issued", "expires")):
        raise ValueError("invalid catalog metadata")
    if not 1 <= doc["serial"] < 2**31 or not 0 < doc["expires"] - doc["issued"] <= 366*86400:
        raise ValueError("serial or validity")
    if doc["issued"] < 0 or now is not None and (doc["issued"] > now+86400 or doc["expires"] <= now):
        raise ValueError("catalog expired or not valid yet")
    if not isinstance(doc["revoked"], list) or not all(digest_ok(s) for s in doc["revoked"]):
        raise ValueError("invalid revocations")
    if not isinstance(doc["packs"], list) or len(doc["packs"]) > 48:
        raise ValueError("invalid pack list")
    codes, hashes = set(), set(doc["revoked"])
    for item in doc["packs"]:
        code, sha = item["code"], item["sha256"]
        if not code_ok(code) or code in codes or not digest_ok(sha) or sha in hashes:
            raise ValueError("invalid, repeated or withdrawn pack")
        if not all(type(item[k]) is int and 1 <= item[k] < 2**31 for k in ("version", "minApp", "size")):
            raise ValueError("invalid pack metadata")
        if item["size"] > LIMIT:
            raise ValueError("pack too large")
        codes.add(code)
        hashes.add(sha)


def inspect(path, item):
    if path.is_symlink() or path.stat().st_size != item["size"]:
        raise ValueError("size mismatch")
    if hashlib.sha256(path.read_bytes()).hexdigest() != item["sha256"]:
        raise ValueError("digest mismatch")
    code = item["code"].encode("ascii")
    header = struct.pack(">4sIB", b"PLP1", item["version"], len(code)) + code
    with gzip.open(path, "rb") as stream:
        if stream.read(len(header)) != header:
            raise ValueError("invalid archive header")
        for name, limit in PARTS.items():
            length, = struct.unpack(">I", stream.read(4))
            if not 0 < length <= limit:
                raise ValueError(f"invalid {name} size")
            data = stream.read(length)
            if len(data) != length:
                raise ValueError(f"truncated {name}")
            if name.endswith(".bin"):
                if not data.startswith(b"PLT1"):
                    raise ValueError(f"invalid {name} header")
            else:
                data.decode("utf-8")
        if stream.read(1):
            raise ValueError("trailing archive data")


def verify(folder, public, allow_expired=False, channel="beta"):
    path = folder / "manifest.json"
    if path.is_symlink() or path.stat().st_size > 32768:
        raise ValueError("invalid manifest")
    envelope = json.loads(path.read_bytes())
    if envelope["keyId"] != hashlib.sha256(public).hexdigest()[:16]:
        raise ValueError("key id mismatch")
    message = base64.b64decode(envelope["payload"], validate=True)
    signature = base64.b64decode(envelope["signature"], validate=True)
    with tempfile.TemporaryDirectory() as tmp:
        key, sig = Path(tmp)/"pub.der", Path(tmp)/"signature"
        key.write_bytes(public)
        sig.write_bytes(signature)
        check = subprocess.run(["openssl", "dgst", "-sha256", "-keyform", "DER",
                                "-verify", key, "-signature", sig], input=message, capture_output=True)
        if check.returncode:
            raise ValueError("signature mismatch")
    doc = json.loads(message)
    validate(doc, None if allow_expired else int(time.time()), channel)
    for item in doc["packs"]:
        inspect(folder / (item["sha256"] + ".plp"), item)
    return doc


def upgrade(old, new):
    if old["channel"] != new["channel"]:
        raise ValueError("wrong channel")
    if new["serial"] <= old["serial"] or not set(old["revoked"]) <= set(new["revoked"]):
        raise ValueError("catalog rollback")
    index = {i["code"]: i for i in new["packs"]}
    for item in old["packs"]:
        nxt = index.get(item["code"])
        if nxt is None:
            if item["sha256"] not in new["revoked"]:
                raise ValueError("withdrawing a pack requires revocation")
        elif nxt != item and nxt["version"] <= item["version"]:
            raise ValueError("pack version must increase")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("folder", type=Path)
    parser.add_argument("--pub", type=Path, required=True)
    parser.add_argument("--previous", type=Path)
    parser.add_argument("--channel", choices=("beta", "stable"), default="beta")
    args = parser.parse_args()
    key = public_der(args.pub)
    doc = verify(args.folder, key, channel=args.channel)
    if args.previous:
        upgrade(verify(args.previous, key, True, channel=args.channel), doc)
    print("Verified", args.channel, "catalog", doc["serial"])
    for pack in doc["packs"]:
        print(pack["code"], pack["version"], pack["size"], pack["sha256"])
