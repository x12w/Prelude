"""Exercise the signed Android feed with ephemeral keys and no network."""
import json
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest

import interest_feed as feed


def fixture():
    return SimpleNamespace(
        catalog={k: dict(version=1, title=title, category='分类', intro='说明', tags=[k])
                 for k, title in [('first','青水'), ('second','摸头村')]},
        entries={'first': [('青水','qing shui',6)], 'second': [('摸头村','mo tou cun',20)]},
        notes={('first','青水'): '词条示例'},
        bundles={'both': dict(title='组合',members=['first','second'])})


class ChannelTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.key = self.root/'test.pem'
        subprocess.run(['openssl','ecparam','-name','prime256v1','-genkey','-noout','-out',self.key],check=True)
        self.public = feed.public_der(self.key, True)
        self.lib = fixture()
        self.one, self.two = self.root/'one', self.root/'two'
        self.doc = feed.build(self.one,self.lib,self.key,'beta',1,62)

    def test_directory_only(self):
        doc, packs = feed.verify(self.one,self.public)
        data = (self.one/(doc['sha256']+'.catalog')).read_bytes()
        self.assertEqual(data, feed.compile_feed(self.lib)[0])
        self.assertNotIn('词条示例'.encode(), data)
        self.assertNotIn(b'PreludeWords1', data)
        self.assertEqual(set(packs),{'first','second'})
        self.assertEqual(packs['first']['examples'],'青水:qing shui')
        with self.assertRaises(ValueError):
            feed.build(self.one,self.lib,self.key,'beta',1,62)
        with self.assertRaises(ValueError):
            feed.verify(self.one,self.public,'stable')
        signed = (self.one/'manifest.json').read_bytes()
        for now in (doc['expires'],doc['issued']-86401):
            with self.assertRaises(ValueError):
                feed.verify_envelope(signed,self.public,'beta',now)
        wrong = json.loads(signed)
        wrong['payload'] = wrong['payload'][:-4]+'AAAA'
        with self.assertRaises(ValueError):
            feed.verify_envelope(feed.compact(wrong),self.public,'beta',None)

    def test_tamper_and_link(self):
        for suffix in ('.catalog','.pdi'):
            path = next(self.one.glob('*'+suffix))
            original = path.read_bytes()
            path.write_bytes(original[:-1]+b'X')
            with self.assertRaises(ValueError):
                feed.verify(self.one,self.public)
            other = self.root/('outside'+suffix)
            other.write_bytes(original)
            path.unlink()
            path.symlink_to(other)
            with self.assertRaises(ValueError):
                feed.verify(self.one,self.public)
            path.unlink()
            path.write_bytes(original)
        feed.verify(self.one,self.public)

    def test_versions_and_revocation(self):
        before = feed.verify(self.one,self.public)
        sha = before[1]['first']['sha256']
        self.lib.notes['first','青水'] = '已修订释义'
        with self.assertRaises(ValueError):
            feed.build(self.two,self.lib,self.key,'beta',2,62,previous=self.one)
        self.assertFalse(self.two.exists())
        self.lib.catalog['first']['version'] = 2
        with self.assertRaises(ValueError):
            feed.build(self.two,self.lib,self.key,'beta',1,62,previous=self.one)
        feed.build(self.two,self.lib,self.key,'beta',2,62,previous=self.one,revoked=[sha])
        after = feed.verify(self.two,self.public)
        feed.upgrade(before,after)
        self.assertEqual(before[1]['second'], after[1]['second'])
        self.assertNotEqual(after[1]['first']['sha256'], sha)
        self.assertIn(sha,after[0]['revoked'])
        three = self.root/'three'
        feed.build(three,self.lib,self.key,'beta',3,62,previous=self.two)
        self.assertEqual(feed.verify(three,self.public)[0]['revoked'],[sha])
        with self.assertRaises(ValueError):
            feed.build(self.root/'bad',fixture(),self.key,'beta',1,62,revoked=[sha])

    def test_limits_and_identity(self):
        doc, packs = feed.verify(self.one,self.public)
        first = packs['first']
        body = (self.one/(first['sha256']+'.pdi')).read_bytes()
        with self.assertRaises(ValueError):
            feed.validate_file('second',first,body)
        for bad in (b'\n', b'x\tnote\n', '青水\t重复\n'.encode()):
            item = dict(first,size=len(body+bad),sha256=feed.digest(body+bad))
            with self.assertRaises(ValueError):
                feed.validate_file('first',item,body+bad)
        data = (self.one/(doc['sha256']+'.catalog')).read_bytes()
        for corrupt in (data.replace(b'first',b'../path'),data.replace(b'first second',b'first first'),
                        data.replace(b'first second',b'first missing'),data[:-1],data.replace(b'\t1\t',b'\t01\t')):
            with self.assertRaises(ValueError):
                feed.entries(dict(doc,size=len(corrupt),sha256=feed.digest(corrupt)),corrupt)


if __name__ == '__main__':
    unittest.main()
