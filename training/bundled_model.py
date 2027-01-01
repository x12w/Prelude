"""Read the candidate model from an APK, packed or not. Standard library only.

Inverse of planes() in android/tools/pack_assets.py, with the same checks as
BundledData.java. The other PBA1 codecs never hold a model and are rejected.
"""
import struct
import zlib

HEADER = struct.Struct(">4sBII")
MAGIC = b"PBA1"
PLANES = 5
MAX_FILE = 16 << 20
# Incompressible planes grow slightly in zlib. Leave room for that overhead.
MAX_ENTRY = MAX_FILE + (64 << 10)


def unpack_model(data):
    """Return the original bytes. Files without the PBA1 mark pass unchanged."""
    if data[:4] != MAGIC:
        return data
    if len(data) < HEADER.size:
        raise ValueError("truncated packed model header")
    _, kind, size, checksum = HEADER.unpack_from(data)
    if kind != PLANES:
        raise ValueError(f"packed model has type {kind}, expected {PLANES}")
    if not 0 < size <= MAX_FILE:
        raise ValueError(f"packed model size {size} is outside 1..{MAX_FILE}")
    view = memoryview(data)
    out = bytearray(size)
    pos = HEADER.size
    for plane in range(4):
        if len(data) - pos < 4:
            raise ValueError(f"truncated length of plane {plane}")
        length, = struct.unpack_from(">I", data, pos)
        pos += 4
        if not 0 < length <= len(data) - pos:
            raise ValueError(f"invalid compressed length of plane {plane}")
        expected = len(range(plane, size, 4))
        decoder = zlib.decompressobj()
        try:
            # One spare byte reveals oversized output without inflating it all.
            part = decoder.decompress(view[pos:pos+length], expected + 1)
        except zlib.error as error:
            raise ValueError(f"damaged plane {plane}: {error}") from error
        if len(part) != expected or not decoder.eof or decoder.unused_data:
            raise ValueError(f"plane {plane} does not hold exactly {expected} bytes")
        out[plane::4] = part
        pos += length
    if pos != len(data):
        raise ValueError("trailing data after packed model")
    if zlib.crc32(out) != checksum:
        raise ValueError("packed model CRC32 mismatch")
    return bytes(out)


def read_model(archive, name="assets/model.onnx"):
    """Read a model from an open ZipFile without trusting its declared size."""
    info = archive.getinfo(name)
    if info.file_size > MAX_ENTRY:
        raise ValueError(f"{name} is larger than {MAX_ENTRY} bytes")
    with archive.open(info) as source:
        data = source.read(MAX_ENTRY + 1)
    if len(data) != info.file_size:
        raise ValueError(f"{name} is incomplete")
    return unpack_model(data)
