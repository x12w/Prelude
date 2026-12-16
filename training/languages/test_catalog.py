#!/usr/bin/env python3
"""Use only an ephemeral key and a temporary copy of the local PLP1 fixtures."""
import argparse
import base64
import json
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from catalog import network, public_der, verify
from package import build


class ReaderVersionTest(unittest.TestCase):
    def test_new_formats_require_the_first_public_reader(self):
        def matrix(rows, columns):
            return struct.pack(">f", .01) * rows + bytes(rows * columns)

        keys = (struct.pack(">4s5I", b"PLG1", 28, 32, 112, 24, 1) + matrix(28, 32)
                + matrix(336, 32) + matrix(336, 112) + bytes(4 * 672)
                + matrix(26, 112) + bytes(4 * 26))
        layer = (bytes(4 * 320) + matrix(240, 80) + matrix(80, 80)
                 + matrix(240, 80) + bytes(4 * 240) + matrix(80, 240) + bytes(4 * 80))
        words = (struct.pack(">4s4H", b"PLT2", 8192, 80, 16, 4) + bytes(4 * 8190)
                 + matrix(8192, 80) + layer * 4 + bytes(4 * 160))
        for data, is_key in ((keys, True), (words, False)):
            with self.subTest(format=data[:4]):
                for version in (57, 58):
                    with self.assertRaisesRegex(ValueError, "unsupported minimum"):
                        network(data, is_key, 26, 8190, version)
                network(data, is_key, 26, 8190, 59)
                network(data, is_key, 26, 8190, 57, offline_preview=True)
                with self.assertRaises(ValueError):
                    network(data[:-1], is_key, 26, 8190, 57, offline_preview=True)


class CatalogTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temporary.cleanup)
        cls.temp = Path(cls.temporary.name)
        cls.key = cls.temp / "temp.pem"
        subprocess.run(["openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout",
                        "-out", cls.key], check=True, capture_output=True)
        cls.public = public_der(cls.key, True)
        cls.base = cls.temp / "initial"
        cls.first = build(cls.options(cls.base))

    @classmethod
    def options(cls, out, **kwargs):
        params = dict(work=WORK, out=out, key=cls.key, previous=None, version=1, min_app=53,
                      days=180, serial=1, revoke=[], code=None, catalog_only=False)
        params.update(kwargs)
        return argparse.Namespace(**params)

    def test_independent_update(self):
        folder = self.temp / "second"
        new = build(self.options(folder, code=["ja"], version=2, serial=2, previous=self.base))
        self.assertEqual(verify(folder, self.public), new)
        self.assertEqual(len(new["packs"]), 7)
        for old, nxt in zip(self.first["packs"], new["packs"]):
            if old["code"] == "ja":
                self.assertNotEqual(old["sha256"], nxt["sha256"])
                self.assertEqual(nxt["version"], 2)
            else:
                self.assertEqual(old, nxt)
        removed = new["packs"][0]["sha256"]
        third = build(self.options(self.temp/"third", serial=3, catalog_only=True,
                                   previous=folder, revoke=[removed]))
        self.assertEqual(len(third["packs"]), 6)
        self.assertEqual(third["revoked"], [removed])
        with self.assertRaises(ValueError):
            build(self.options(self.temp/"resurrect", serial=4, version=2, code=["ja"],
                               previous=self.temp/"third"))

    def test_promote_preserves_bytes_and_versions(self):
        beta = self.temp / "ko-update"
        before = build(self.options(beta, version=2, code=["ko"], min_app=54, serial=2, previous=self.base))
        folder = self.temp / "stable"
        options = dict(channel="stable", from_beta=beta, min_app=55)
        new = build(self.options(folder, **options))
        self.assertEqual(verify(folder, self.public, channel="stable"), new)
        with self.assertRaises(ValueError):
            verify(folder, self.public)
        with self.assertRaises(ValueError):
            verify(beta, self.public, channel="stable")
        self.assertEqual(new["serial"], 1)
        for prev, nxt in zip(before["packs"], new["packs"]):
            self.assertEqual(dict(prev, minApp=55), nxt)
            name = nxt["sha256"] + ".plp"
            self.assertEqual((folder/name).read_bytes(), (beta/name).read_bytes())
        with self.assertRaises(ValueError):
            build(self.options(self.temp / "wrong-channel", **options, previous=self.base, serial=3))
        with self.assertRaises(ValueError):
            build(self.options(self.temp / "withdrawn", **options, revoke=[new["packs"][0]["sha256"]]))

    def test_invalid_changes(self):
        for options in [dict(code=["../es"]), dict(code=["en"]), dict(code=["ja", "ja"]),
                        dict(previous=self.base), dict(serial=2, previous=self.base, min_app=54, code=["fr"]),
                        dict(serial=2, previous=self.base, key=None), dict(catalog_only=True),
                        dict(min_app=1), dict(revoke=["*"])]:
            with self.subTest(options=options), self.assertRaises(ValueError):
                build(self.options(self.temp/"bad", **options))

    def test_reject_tampering(self):
        folder = self.temp/"tampered"
        shutil.copytree(self.base, folder)
        index = folder/"manifest.json"
        data = index.read_bytes()
        envelope = json.loads(data)
        payload = json.loads(base64.b64decode(envelope["payload"]))
        payload["serial"] += 1
        envelope["payload"] = base64.b64encode(json.dumps(payload).encode()).decode()
        index.write_text(json.dumps(envelope))
        with self.assertRaises(ValueError):
            verify(folder, self.public)
        index.write_bytes(data)
        path = folder/(payload["packs"][0]["sha256"] + ".plp")
        with path.open("r+b") as out:
            out.write(b"corrupt")
        with self.assertRaises(ValueError):
            verify(folder, self.public)


if __name__ == "__main__":
    WORK = Path(sys.argv.pop(1))
    unittest.main()
