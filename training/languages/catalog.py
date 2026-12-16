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


def network(data, keys, alphabet, words, min_app, *, offline_preview=False):
    """Enforce the same shape, length and scale bounds as the Android reader."""
    if data.startswith(b'PLT1'):
        return  # Original format. Its fixed Transformer reader is still supported.
    # The isolated previews carried an early reader. The first public build
    # with PLG1/PLT2 support is 0.2.4, including on the Beta channel.
    if min_app < (57 if offline_preview else 59):
        raise ValueError('unsupported minimum app version')

    def vector(n, scales=False):
        nonlocal at
        if len(data) < at+4*n:
            raise ValueError('truncated model')
        values = struct.unpack_from('>'+str(n)+'f', data, at)
        if not all((0 < x < .25 if scales else abs(x) < 64) for x in values):
            raise ValueError('invalid model parameter')
        at += 4*n

    def matrix(n, d):
        nonlocal at
        vector(n, True)
        at += n*d

    if data.startswith(b'PLT2'):
        if (keys or words<8190 or len(data)<12
                or struct.unpack_from('>4H',data,4)!=(8192,80,16,4)):
            raise ValueError('compact word model shape')
        at=12
        vector(8190)
        matrix(8192,80)
        for _ in range(4):
            vector(320)
            matrix(240,80)
            matrix(80,80)
            matrix(240,80)
            vector(240)
            matrix(80,240)
            vector(80)
        vector(160)
        if at!=len(data):
            raise ValueError('unexpected compact model size')
        return

    if len(data) < 24 or not data.startswith(b'PLG1'):
        raise ValueError('unsupported network format or minimum app version')
    size, dim, hidden, window, flag = struct.unpack_from('>5I', data, 4)
    shape = (size, dim, hidden, window, flag)
    if keys:
        if not 2 <= alphabet <= 64 or shape != (alphabet+2, 32, 112, 24, 1):
            raise ValueError('key model shape')
    elif words < 8190 or shape != (8192, 96, 160, 16, 0):
        raise ValueError('candidate model shape')
    at = 24

    matrix(size, dim)
    matrix(3*hidden, dim)
    matrix(3*hidden, hidden)
    vector(3*hidden)
    vector(3*hidden)
    outputs = alphabet if keys else dim
    matrix(outputs, hidden)
    vector(outputs)
    if not keys:
        vector(2*dim)
        vector(size-2)
    if at != len(data):
        raise ValueError('unexpected model size')


def items(doc):
    # Older PLP1 readers ignore unknown envelope fields. Keeping English
    # outside 'packs' prevents them rejecting *all* seven existing languages.
    yield from doc["packs"]
    if "english" in doc:
        yield doc["english"]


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
    for pos, item in enumerate(items(doc)):
        if not isinstance(item, dict):
            raise ValueError("invalid pack row")
        code, sha = item["code"], item["sha256"]
        is_english = pos == len(doc["packs"])
        if (not (code == "en" if is_english else code_ok(code))
                or code in codes or not digest_ok(sha) or sha in hashes):
            raise ValueError("invalid, repeated or withdrawn pack")
        if not all(type(item[k]) is int and 1 <= item[k] < 2**31 for k in ("version", "minApp", "size")):
            raise ValueError("invalid pack metadata")
        if is_english and item["version"] < 2:
            raise ValueError("the built-in English version is reserved")
        if is_english and item["minApp"] < 60:
            raise ValueError("English updates require a reader newer than Prelude 0.2.4")
        if item["size"] > LIMIT:
            raise ValueError("pack too large")
        codes.add(code)
        hashes.add(sha)


def inspect(path, item, *, offline_preview=False):
    if path.is_symlink() or path.stat().st_size != item["size"]:
        raise ValueError("size mismatch")
    if hashlib.sha256(path.read_bytes()).hexdigest() != item["sha256"]:
        raise ValueError("digest mismatch")
    if item["code"] == "en":
        import english_pack
        return english_pack.inspect(path, item["version"])
    code = item["code"].encode("ascii")
    header = struct.pack(">4sIB", b"PLP1", item["version"], len(code)) + code
    with gzip.open(path, "rb") as stream:
        if stream.read(len(header)) != header:
            raise ValueError("invalid archive header")
        alphabet = words = 0
        for name, limit in PARTS.items():
            length, = struct.unpack(">I", stream.read(4))
            if not 0 < length <= limit:
                raise ValueError(f"invalid {name} size")
            data = stream.read(length)
            if len(data) != length:
                raise ValueError(f"truncated {name}")
            if name.endswith(".bin"):
                network(data, name == 'keys.bin', alphabet, words, item['minApp'],
                        offline_preview=offline_preview)
            else:
                text = data.decode("utf-8")
                if name == 'alphabet.txt':
                    alphabet = len(text)
                if name == 'words.tsv':
                    words = len(text.splitlines())
        if stream.read(1):
            raise ValueError("trailing archive data")


def verify(folder, public, allow_expired=False, channel="beta", *, offline_preview=False):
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
    for item in items(doc):
        inspect(folder / (item["sha256"] + ".plp"), item, offline_preview=offline_preview)
    return doc


def upgrade(old, new):
    if old["channel"] != new["channel"]:
        raise ValueError("wrong channel")
    if new["serial"] <= old["serial"] or not set(old["revoked"]) <= set(new["revoked"]):
        raise ValueError("catalog rollback")
    index = {i["code"]: i for i in items(new)}
    for item in items(old):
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
    for pack in items(doc):
        print(pack["code"], pack["version"], pack["size"], pack["sha256"])
