"""Run python3 training/test_incomplete.py. Requires the training dependencies."""
from pathlib import Path
import tempfile
import unittest

import numpy as np

import incomplete_inputs as samples
import train_incomplete as fit


class TypingTests(unittest.TestCase):
    def test_shorthand(self):
        def code(r):
            return samples.spell(["zhong", "guo", "ren"], bytes([r]) + bytes(31))[1]
        self.assertEqual([code(r) for r in [0, 29, 36, 44, 69]],
                         ["zgr", "zhgr", "z'g'r", "zhonggr", "zgren"])
        self.assertEqual(samples.spell(["wo", "ai", "ni"], bytes(32))[1], "wain")
        self.assertEqual(samples.spell(["ni", "hao"], bytes([82]) + bytes(31)), ("mixed_tail", "nha"))
        self.assertEqual(samples.spell(["ni", "hao"], bytes([88]) + bytes(31)), ("tail", "niha"))

    def test_wrong_source(self):
        with tempfile.TemporaryDirectory() as root:
            file = Path(root) / "corpus.txt"
            file.write_text("fixture", encoding="utf-8")
            with self.assertRaises(ValueError):
                samples.checked(file, samples.CORPUS)

    def test_unrecalled_target_is_not_used_as_gold(self):
        with tempfile.TemporaryDirectory() as root:
            file = Path(root) / "rows.tsv"
            head = fit.FORMAT + "\t11\t20\n"
            route = "\t0" * 11
            group = "\t0" * 42
            file.write_text(head + "1\t-1" + route + "\n0\t1" + route + group + "\n")
            x, labels, beam, targets = fit.dataset(file)
            self.assertEqual(labels.tolist(), [1, 0])
            self.assertEqual(targets.tolist(), [1])
            self.assertEqual(len(x), 2)
            self.assertTrue((beam[0, 2:, 0] < -1000).all())
            for index in [2, -1, .5, "nan"]:
                file.write_text(head + "1\t-1" + route + "\n0\t" + str(index) + route + group + "\n")
                with self.assertRaises(ValueError):
                    fit.dataset(file)

    def test_losses_learn_the_right_direction(self):
        x = np.array([[1., -1.], [1., 1.]] * 12)
        weights = fit.classifier(x, np.array([0., 1.] * 12))
        self.assertGreater(weights[1], 0)
        beam = np.zeros((20, 2, 3))
        beam[:, :, 1] = 1
        beam[:, 0, 2] = -1
        beam[:, 1, 2] = 1
        w = fit.ranker(beam, np.ones(20, dtype=int))
        self.assertGreater(w[1], 0)
        self.assertTrue(np.allclose(w, fit.ranker(beam[:, ::-1], np.zeros(20, dtype=int))))


if __name__ == "__main__":
    unittest.main()
