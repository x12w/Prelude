#!/usr/bin/env python3
"""PLE1 tests. --fixtures writes synthetic test-only updates for the Android probes."""
from argparse import Namespace
import gzip
import hashlib
import math
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

from catalog import public_der, validate, verify
import english_pack as pack
from package import build

DATA = Path(os.environ.get('ENGLISH_DATA', pack.ROOT/'data'))


def fixtures(root):
    source = root/'en/pack'
    pack.seed(source, DATA)
    (root/'base.plp').write_bytes(pack.pack(source, 2))
    # A visibly different word, next-word distribution and key distribution.
    # Set only existing numeric slots in a private copy. No graph editing.
    _, (words, keys) = pack.template()
    with (source/'en_words.tsv').open('ab') as f:
        f.write(b'preludefixture\t1\n')
    with (source/'en_bigram.tsv').open('ab') as f:
        # Only present in the dictionary. This new pair has no neural label.
        f.write(b'preludefixture\tpreludefixture\t35\n')

    def bias(path, spec, n, index):
        data = bytearray(path.read_bytes())
        start, = [pos for pos, size, kind in spec[2] if size == n*4 and kind == 1]
        struct.pack_into('<f', data, len(data)-spec[0]+start+index*4, 60.)
        path.write_bytes(data)

    model = source/'daily-en.bin'
    labels, _ = pack.split(model.read_bytes())
    bias(model, words, 12286, labels.splitlines().index(b'tomorrow'))
    bias(source/'keys.onnx', keys, 60, 26+25)
    (root/'changed.plp').write_bytes(pack.pack(source, 3))
    raw = bytearray(gzip.decompress((root/'changed.plp').read_bytes()))
    pos = 42
    for _ in range(3):
        pos += 4+struct.unpack_from('>I', raw, pos)[0]
    pos += 4
    for _, size, kind in words[2]:
        if kind:
            struct.pack_into('<f', raw, pos, math.nan)
            break
        pos += size
    (root/'invalid.plp').write_bytes(gzip.compress(raw, mtime=0))


class EnglishTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.work = Path(temp.name)
        fixtures(cls.work)
        cls.source = cls.work/'en/pack'

    def test_text(self):
        data = self.source
        w, p = [(data/name).read_bytes() for name in ('en_words.tsv', 'en_bigram.tsv')]
        labels, _ = pack.split((data/'daily-en.bin').read_bytes())
        bad = [(w[:-1], p, labels), (w+b'b\t1\nb\t1\n', p, labels),
               (w+b'aardvarkbad\t2\n', p, labels), (w+b'bad1\t1\n', p, labels),
               (w, p+b'zzzunknown\ta\t1\n', labels), (w, p, labels.replace(b'\n', b'\rx\n', 1)),
               (w, p+p.splitlines()[0]+b'\n', labels)]
        for i, args in enumerate(bad):
            with self.subTest(case=i), self.assertRaises(ValueError):
                pack.check_text(*args, b'notice')

    def test_fixed_graph(self):
        g = bytearray((self.source/'keys.onnx').read_bytes())
        _, (_, key_spec) = pack.template()
        g[0] ^= 1
        with self.assertRaisesRegex(ValueError, "operator graph"):
            pack.values(g, key_spec)
        with self.assertRaisesRegex(ValueError, "weight range"):
            pack.inspect(self.work/'invalid.plp', 3)
        with self.assertRaises(ValueError):
            pack.inspect(self.work/'changed.plp', 4)
        with self.assertRaises(ValueError):
            pack.pack(self.source, 1)

    def test_signed_upgrade(self):
        key = self.work/'ephemeral.pem'
        subprocess.run(['openssl','ecparam','-name','prime256v1','-genkey','-noout','-out',key], check=True)
        public = public_der(key, True)

        def attempt(serial, version, *, revoke=(), previous=None):
            dest = self.work/str(serial)
            doc = build(Namespace(work=self.work, out=dest, code=[] if revoke else ['en'],
                                  version=version, serial=serial, min_app=60, days=3, key=key,
                                  catalog_only=bool(revoke), previous=previous, revoke=revoke))
            self.assertEqual(doc, verify(dest, public))
            return doc

        doc = attempt(1, 3)
        self.assertEqual(doc['packs'], [])
        item = doc['english']
        self.assertEqual(item['sha256'], hashlib.sha256((self.work/'changed.plp').read_bytes()).hexdigest())
        for update in (dict(english=dict(item, code='zh')), dict(english=dict(item, minApp=59)),
                       dict(english=dict(item, version=1)), dict(packs=[item]), dict(revoked=[item['sha256']])):
            with self.assertRaises(ValueError):
                validate(dict(doc, **update), None)
        with self.assertRaises(ValueError):
            attempt(2, 2, previous=self.work/'1')
        newer = attempt(3, 4, previous=self.work/'1')
        withdrawn = attempt(4, 4, previous=self.work/'3', revoke=[newer['english']['sha256']])
        self.assertNotIn('english', withdrawn)


if __name__ == '__main__':
    if len(sys.argv)==3 and sys.argv[1]=='--fixtures':
        fixtures(Path(sys.argv[2]))
    else:
        unittest.main()
