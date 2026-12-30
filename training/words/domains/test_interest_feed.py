"""Exercise the signed Android feed with ephemeral keys and no network."""
import json
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import interest_feed as feed


def fixture():
    return SimpleNamespace(
        catalog={k: dict(version=1, title=title, category='分类', intro='说明', tags=[k])
                 for k, title in [('first','青水'), ('second','摸头村')]},
        entries={'first': [('青水','qing shui',6)], 'second': [('摸头村','mo tou cun',20)]},
        notes={('first','青水'): '词条示例'},
        bundles={'both': dict(title='组合',members=['first','second'])})


class SeedTests(unittest.TestCase):
    def test_android_validates_both_directories_before_writing(self):
        from locale_feed import LOCALES
        from stage_android import BUNDLES, HEADER, line, stage

        def catalog(rows, locale=False, first='zh-base', count=1, size=150):
            data = [LOCALES if locale else HEADER]
            for i in range(rows):
                key = 'zh-chat' if locale else first
                extra = ['zh', '名称'] if locale else []
                data.append(line(key+str(i), 'topic', 'name', 'intro', 'tags', 1,
                                 count, size, '1'*64, '词:ci', *extra))
            return ('\n'.join([*data, BUNDLES, ''])).encode()

        with tempfile.TemporaryDirectory() as root, patch('stage_android.Lexicons'), \
                patch('stage_android.compile_feed') as base, patch('locale_feed.compile_locales') as extra:
            dest = Path(root) / 'interests'
            for cn, more in [(catalog(257), catalog(768, True)),
                             (catalog(10, count=5000), catalog(11, True, count=5000)),
                             (catalog(10, size=500000), catalog(8, True, size=500000)),
                             (catalog(1, first='zh-chat'), catalog(1, True))]:
                base.return_value, extra.return_value = (cn, {}), (more, {})
                with self.assertRaisesRegex(ValueError, 'combined directory limits|catalog ID reuse'):
                    stage(dest, True)
                self.assertFalse(dest.exists())
            base.return_value = (catalog(256), {})
            extra.return_value = (catalog(768, True), {})
            stage(dest, True)
            self.assertEqual((dest/'catalog.tsv').read_bytes(), base.return_value[0])
            self.assertEqual((dest/'locales.tsv').read_bytes(), extra.return_value[0])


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

    def test_locale_revisions(self):
        from locale_feed import revisions, compile_locales
        table = self.root/'locale_versions.tsv'
        table.write_text("pack\tversion\nfr-groupe\t2\n", encoding='utf8')
        self.assertEqual(revisions(self.root), {'fr-groupe': 2})
        for rows in ('fr-groupe\t2\nfr-groupe\t3', 'fr-groupe\t0', 'fr-groupe\t123456789012'):
            table.write_text("pack\tversion\n"+rows+"\n", encoding='utf8')
            with self.assertRaises(ValueError):
                revisions(self.root)
        with self.assertRaises(ValueError):
            compile_locales(versions={'en-bad-id': 2})

    def test_signed_locales(self):
        from locale_feed import compile_locales, without_shortcuts
        extra, files = compile_locales()
        feed.build(self.two, self.lib, self.key, 'beta', 2, 62, previous=self.one, locales=(extra, files))
        doc, items = feed.verify(self.two, self.public)
        self.assertEqual(doc['sha256'], self.doc['sha256'])
        self.assertEqual(len(files), 766)
        self.assertEqual(len(items), len(self.lib.catalog) + len(files))
        self.assertEqual(items['zh-naruto-lab']['version'], 2)
        self.assertEqual(items['ja-xlibrary']['version'], 1)
        self.assertEqual(items['en-party']['version'], 3)
        self.assertEqual(items['zh-snovel']['version'], 1)
        self.assertEqual(len({x['locale'] for x in items.values() if 'locale' in x}), 49)
        self.assertEqual(items['en-gbcraft']['locale'], 'en-GB')
        self.assertNotIn('mise à jour'.encode(), extra)
        p = self.two/(doc['localesSha256']+'.catalog')
        p.write_bytes(extra[:-1]+b'x')
        with self.assertRaises(ValueError):
            feed.verify(self.two,self.public)
        p.write_bytes(extra)
        with self.assertRaises(ValueError):
            feed.build(self.root/'missing',self.lib,self.key,'beta',3,62,previous=self.two)
        item = items['fr-groupe']
        raw = files[item['sha256']+'.pdi']
        self.assertIn('mise à jour'.encode(), raw)
        base = without_shortcuts(raw)
        self.assertNotEqual(raw,base)
        def bad(data):
            meta = dict(item,size=len(data),sha256=feed.digest(data))
            with self.assertRaises(ValueError):
                feed.validate_file('fr-groupe',meta,data)
        bad(raw.replace(b'fr-groupe',b'en-groupe',1))
        bad(raw.replace(b'fr\t',b'en\t',1))
        bad(raw[:-1])
        for block in ('0\n','1\nphrase\tfoo\t-\n','1\nword\tfoo\t-\n',
                      '2\nform\tfoo\t-\nform\tfoo\t-\n', '1\nform\tfoo\x1ebar\t-\n'):
            bad(base+b'PreludeShortcuts1\t'+block.encode())

    def test_language_binding(self):
        from locale_feed import LOCALES, language
        from stage_android import line, BUNDLES
        for scope in ('fr','en-Hans','en-GB-CA','en-123','EN','en_US'):
            with self.assertRaises(ValueError):
                language('en-gbcraft',scope)
        def row(code):
            return line(code+'-talk','topic','name','intro','tags',1,1,150,'1'*64,
                        'word:word',code,'名称')
        raw=('\n'.join([LOCALES,row('fr'),row('en'),BUNDLES,
                         'both\tpair\tfr-talk en-talk'])+'\n').encode()
        with self.assertRaises(ValueError):
            feed.entries(dict(size=len(raw),sha256=feed.digest(raw),locales=True,revoked=[]),raw)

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
