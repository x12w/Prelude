"""Synthetic packed models only. Needs neither torch, NumPy, ONNX Runtime nor an APK."""
import importlib.util
import io
from pathlib import Path
import random
import struct
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile
import zlib

import bundled_model
from bundled_model import MAX_ENTRY, MAX_FILE, read_model, unpack_model

HERE = Path(__file__).resolve().parent


def source(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


pack = source("pack_assets_for_test", HERE.parent / "android/tools/pack_assets.py").pack
RAW = b"\x08\x08" + random.Random(5).randbytes(4001) + bytes(3000)


def container(parts, size=len(RAW), crc=zlib.crc32(RAW), kind=5, magic=b"PBA1"):
    return (struct.pack(">4sBII", magic, kind, size, crc)
            + b"".join(struct.pack(">I", len(p)) + p for p in parts))


def planes(data=RAW):
    return [zlib.compress(data[i::4], 9) for i in range(4)]


def apk(data, method=ZIP_STORED, **extra):
    target = io.BytesIO()
    with ZipFile(target, "w", method) as z:
        z.writestr("assets/model.onnx", data)
        for name, value in extra.items():
            z.writestr("assets/" + name.replace("_", "."), value)
    target.seek(0)
    return target


class BundledModelTests(unittest.TestCase):
    def rejected(self, data, message):
        with self.assertRaisesRegex(ValueError, message):
            unpack_model(data)

    def test_plain_files_pass_unchanged(self):
        for data in (RAW, b"", b"P", b"PBA", b"PBA2" + RAW):
            self.assertEqual(unpack_model(data), data)

    def test_real_packer_round_trip(self):
        # Every remainder, including planes that are empty.
        for size in (1, 2, 3, 4, 5, 6, 7, 8, len(RAW)):
            with self.subTest(size=size):
                self.assertEqual(unpack_model(pack("model.onnx", RAW[:size])), RAW[:size])
        self.assertEqual(container(planes()), pack("model.onnx", RAW))

    def test_every_truncation_is_rejected(self):
        packed = pack("model.onnx", RAW[:64])
        for n in range(4, len(packed)):
            with self.subTest(n=n), self.assertRaises(ValueError):
                unpack_model(packed[:n])

    def test_header(self):
        for kind in (0, 1, 2, 3, 4, 6, 255):
            self.rejected(container(planes(), kind=kind), "type")
        self.rejected(container(planes(), crc=zlib.crc32(RAW) ^ 1), "CRC32")
        for size in (len(RAW) - 1, len(RAW) + 1):
            self.rejected(container(planes(), size=size), "does not hold")

    def test_planes(self):
        parts = planes()
        self.rejected(container(parts) + b"\0", "trailing")
        self.rejected(container(parts[:3]), "truncated length")
        self.rejected(container([b""] + parts[1:]), "compressed length")
        self.rejected(container([parts[0] + b"\0"] + parts[1:]), "does not hold")
        self.rejected(container([parts[0][:-1]] + parts[1:]), "does not hold")
        self.rejected(container([b"\xff" + parts[0][1:]] + parts[1:]), "damaged")
        # Same sizes and valid zlib streams, but the wrong order.
        even = RAW[:len(RAW) // 4 * 4]
        same = planes(even)
        self.rejected(container([same[1], same[0]] + same[2:], len(even), zlib.crc32(even)), "CRC32")

    def test_size_limit_precedes_decompression(self):
        with patch.object(bundled_model.zlib, "decompressobj") as decoder:
            for size in (0, MAX_FILE + 1, 0xffffffff):
                self.rejected(container(planes(), size=size), "outside")
            decoder.assert_not_called()

    def test_oversized_plane_is_not_fully_inflated(self):
        bomb = zlib.compress(bytes(8 << 20), 9)
        produced = []
        create = zlib.decompressobj

        def watched():
            inner = create()
            outer = MagicMock()

            def decompress(data, limit):
                part = inner.decompress(data, limit)
                produced.append(len(part))
                return part
            outer.decompress.side_effect = decompress
            outer.eof = False
            return outer
        with patch.object(bundled_model.zlib, "decompressobj", watched):
            self.rejected(container([bomb] + planes()[1:]), "does not hold")
        self.assertEqual(produced, [len(RAW[::4]) + 1])

    def test_archive(self):
        for data in (RAW, pack("model.onnx", RAW)):
            for method in (ZIP_STORED, ZIP_DEFLATED):
                with ZipFile(apk(data, method)) as z:
                    self.assertEqual(read_model(z), RAW)
        with ZipFile(apk(bytes(MAX_ENTRY + 1), ZIP_DEFLATED)) as z:
            with patch.object(z, "open") as opened, self.assertRaisesRegex(ValueError, "larger"):
                read_model(z)
            opened.assert_not_called()

    def test_checker_passes_original_bytes_to_runtime(self):
        # Replace the numerical packages. Only the choice of bytes is tested.
        torch = MagicMock()
        torch.no_grad = lambda: lambda function: function
        fakes = {"numpy": MagicMock(), "onnxruntime": MagicMock(), "torch": torch,
                 "tiny_lm": MagicMock(), "train_keys": MagicMock()}
        with patch.dict(sys.modules, fakes):
            checker = source("checker_for_test", HERE / "check_prediction_onnx.py")

        class Stop(Exception):
            pass
        torch.load.side_effect = Stop
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "vocab.txt").write_bytes(b"vocab")
            (root / "model.onnx").write_bytes(b"local model")
            (root / "keys.onnx").write_bytes(b"local keys")
            packed = apk(pack("model.onnx", RAW), vocab_txt=b"vocab", keys_onnx=b"keys")
            plain = apk(RAW, vocab_txt=b"vocab", keys_onnx=b"keys")
            damaged = apk(pack("model.onnx", RAW)[:-1], vocab_txt=b"vocab", keys_onnx=b"keys")
            cases = ((root, packed, [RAW, b"keys"]), (root, plain, [RAW, b"keys"]),
                     (None, damaged, [b"keys"]), (root, None, [b"local model", b"local keys"]),
                     (None, None, [b"local keys"]))
            for lm, archive, expected in cases:
                with self.subTest(expected=expected), patch.object(checker, "load", return_value=(MagicMock(), None)), \
                        patch.object(checker, "session") as session:
                    with self.assertRaises(Stop):
                        checker.compare(lm, root, archive)
                    self.assertEqual([call.args[0] for call in session.call_args_list], expected)
            with patch.object(checker, "session") as session:
                with self.assertRaises(ValueError):
                    checker.compare(root, root, damaged)
                session.assert_not_called()


if __name__ == "__main__":
    unittest.main()
