"""Exercise offline preview receipts without application keys or an emulator."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from catalog_assets import check_preview, load_preview, sign_preview


class PreviewCatalogTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.tmp = Path(directory.name)
        self.path = self.tmp/'preview-stable.json'
        self.doc = dict(format='PreludeLanguages1', channel='beta', serial=3,
                        issued=1, expires=30, packs=[], revoked=[])

    def test_repeat_builds_keep_the_exact_envelope(self):
        a = load_preview(self.path, self.doc, 'stable')
        check_preview(a, self.tmp, self.doc, 'stable')
        manifest = (self.tmp/'manifest.json').read_bytes()
        b = load_preview(self.path, dict(self.doc, issued=2), 'stable')
        check_preview(b, self.tmp, self.doc, 'stable')
        self.assertEqual(manifest, (self.tmp/'manifest.json').read_bytes())
        self.assertEqual(a, b)
        self.assertEqual(set(a['current']), {'manifest', 'public'})
        self.assertEqual(set(json.loads(a['current']['manifest'])), {'keyId', 'signature', 'payload'})

    def test_previous_receipts_require_a_later_signed_catalog(self):
        prior = sign_preview(self.doc, 'stable')
        current = sign_preview(dict(self.doc, serial=4), 'stable')
        old = json.loads(prior['manifest'])['keyId']
        keys = check_preview({'current': current, 'previous': [prior]}, self.tmp, self.doc, 'stable')
        self.assertIn(old, keys)
        self.assertEqual((self.tmp/'manifest.json').read_text(), current['manifest'])
        with self.assertRaisesRegex(ValueError, 'rollback'):
            check_preview({'current': prior, 'previous': [current]}, self.tmp, self.doc, 'stable')
        with self.assertRaisesRegex(ValueError, 'rollback'):
            other = sign_preview(self.doc, 'stable')
            check_preview({'current': prior, 'previous': [other]}, self.tmp, self.doc, 'stable')

    def test_mismatched_catalog_does_not_replace_a_saved_receipt(self):
        entry = load_preview(self.path, self.doc, 'stable')
        saved = self.path.read_bytes()
        for k, value in [('serial', 4), ('revoked', ['a'*64]), ('packs', [{}])]:
            with self.assertRaises(ValueError):
                check_preview(entry, self.tmp, dict(self.doc, **{k: value}), 'stable')
        with self.assertRaisesRegex(ValueError, 'channel'):
            check_preview(entry, self.tmp, self.doc, 'beta')
        self.assertEqual(saved, self.path.read_bytes())

    def test_old_and_current_key_must_match_signed_catalog(self):
        old = sign_preview(self.doc, 'stable')
        new = sign_preview(dict(self.doc, serial=4), 'stable')
        for current, previous in [(dict(new, public=old['public']), []),
                                  (new, [dict(old, public=sign_preview(self.doc, 'stable')['public'])])]:
            with self.assertRaisesRegex(ValueError, 'key id mismatch'):
                check_preview({'current': current, 'previous': previous}, self.tmp, self.doc, 'stable')


if __name__ == '__main__':
    unittest.main()
