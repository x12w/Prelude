"""Pack the pinned daily-zh PLQ3 constants for the desktop word predictor.

Only reads raw initializer bytes. No graph execution or ONNX library is needed
to build an IME. Keep in sync with training/daily/attention_export.py.
"""
from collections.abc import Iterator
from pathlib import Path
import struct


# Match Engine.usesUmlaut on Android. The source lexicon uses both u and v
# for ü. A global lu -> lv substitution would also return 路 for lv.
UMLAUT = {
    'nu': '女衄钕釹籹恧朒衂',
    'lu': '率旅律绿虑吕滤履侣铝氯屡驴捋缕榈闾褛葎閭垏嵂膂箻繂櫚鋁菉慺馿侶梠呂屢慮濾稆絽綠緑縷藘褸郘鑢驢',
}


def canonical(word, key):
    return tuple(s[0] + 'v' if ch in UMLAUT.get(s, '') else s for ch, s in zip(word, key))


def _blobs(data: memoryview, number: int) -> Iterator[memoryview]:
    """Read a repeated bytes/message field of the known protobuf snapshot."""
    i = 0

    def varint():
        nonlocal i
        value = 0
        for shift in range(0, 64, 7):
            b = data[i]
            i += 1
            value |= (b & 127) << shift
            if b < 128:
                return value
        raise ValueError('varint overflow')

    while i < len(data):
        key = varint()
        wire = key & 7
        if wire == 0:
            varint()
        elif wire in (1, 5):
            i += 8 if wire == 1 else 4
        elif wire == 2:
            length = varint()
            if key >> 3 == number:
                yield data[i:i + length]
            i += length
        else:
            raise ValueError('unexpected wire type')
    if i != len(data):
        raise ValueError('truncated constants')


def _initializers(model: memoryview):
    graph, = _blobs(model, 7)          # ModelProto.graph
    tensors = {}
    for tensor in _blobs(graph, 5):     # GraphProto.initializer
        name, = _blobs(tensor, 8)
        raw, = _blobs(tensor, 9)
        key = name.tobytes().decode()
        if key in tensors:
            raise ValueError('duplicate tensor')
        tensors[key] = raw
    return tensors


def pack_initials(source: Path, dest: Path, *, nine=False) -> None:
    """Extract the fixed PIS1/P9I1 operators. The native host never executes an ONNX graph."""
    data = memoryview(source.read_bytes())
    offset = 4 + 4095 * 2 + 3 * 4096 * (128 + 4)
    header = b'P9I1' if nine else b'PIS1'
    if (len(data) <= offset + 4 or data[:4] != header
            or struct.unpack_from('<I', data, offset)[0] != len(data)-offset-4):
        raise ValueError('bad initials encoder format or size')
    tensors = _initializers(data[offset+4:])
    # PIN1 reads letter initials only. The Android encoder can append separate
    # numeric and complete-syllable rows without changing any desktop weight.
    old = 4096 + 26
    if not nine and len(tensors['emb.weight']) == (old + 642) * 192:
        if len(tensors['emb.weight.scale']) != (old + 642) * 4:
            raise ValueError('invalid phonetic scale table')
        tensors['emb.weight'] = tensors['emb.weight'][:old * 192]
        tensors['emb.weight.scale'] = tensors['emb.weight.scale'][:old * 4]
    with dest.open('wb') as out:
        out.write(b'P9N1' if nine else b'PIN1')
        out.write(data[4:offset])

        def field(name, n):
            value = tensors[name]
            if len(value) != n:
                raise ValueError('unexpected dimensions of ' + name)
            out.write(value)

        def matrix(name, rows, cols, bias=False):
            field(name + '.weight', rows * cols)
            field(name + '.weight.scale', rows * 4)
            if bias:
                field(name + '.bias', rows * 4)

        def norm(name):
            field(name + '.weight', 192 * 4)
            field(name + '.bias', 192 * 4)

        matrix('condition', 128, 192, True)
        field('bias', 4096 * 4)
        matrix('emb', 4096 + 26, 192)
        for i in range(6):
            p = f'layers.{i}.'
            norm(p + 'norm')
            norm(p + 'ffnorm')
            matrix(p + 'qkv', 576, 192)
            matrix(p + 'out', 192, 192)
            matrix(p + 'up', 576, 192, True)
            matrix(p + 'down', 192, 576, True)
        norm('norm')
        field('cos', 65 * 16 * 4)
        field('sin', 65 * 16 * 4)


def pack(source: Path, lexicon: Path, dest: Path) -> None:
    # Caller verifies the SHA-256 digest against the same manifest as Android.
    data = memoryview(source.read_bytes())
    magic, n = struct.unpack_from('>6sI', data)
    kind, vocab, window, length = struct.unpack_from('>4sIII', data, 10 + n)
    if (magic, kind, vocab, window, length) != (b'PLW1zh', b'PLQ3', 16384, 64, len(data) - 26 - n):
        raise ValueError('expected the Mandarin PLQ3 network')
    tensors = _initializers(data[26+n:])
    labels = data[10:10+n].tobytes().decode().splitlines()
    codes = dict.fromkeys(labels)
    with lexicon.open(encoding='utf-8') as lines:
        for line in lines:
            word, spelling, count = line.rstrip().split('\t')
            if word in codes and (not codes[word] or int(count) > codes[word][0]):
                codes[word] = (int(count), ''.join(canonical(word, spelling.split())))
    if not all(codes.values()):
        raise ValueError('missing word pronunciation')
    vocabulary = ''.join(f'{word}\t{codes[word][1]}\n' for word in labels).encode()
    with dest.open('wb') as out:
        out.write(struct.pack('<4sI', b'PWW1', len(vocabulary)))
        out.write(vocabulary)

        def field(name, size):
            raw = tensors[name]
            if len(raw) != size:
                raise ValueError(f'unexpected {name} dimensions')
            out.write(raw)

        def norm(name):
            field(name + '.weight', 192 * 4)
            field(name + '.bias', 192 * 4)

        def matrix(name, rows, columns, scale, bias=False):
            field(name + '.weight', rows * columns)
            field(f'c{scale}', rows * 4)
            if bias:
                field(name + '.bias', rows * 4)

        field('bias', 16382 * 4)
        matrix('emb', 16384, 192, 2)
        for i in range(6):
            prefix = f'layers.{i}.'
            norm(prefix + 'norm')
            norm(prefix + 'ffnorm')
            matrix(prefix + 'qkv', 576, 192, 8 + 14*i)
            matrix(prefix + 'out', 192, 192, 10 + 14*i)
            matrix(prefix + 'up', 576, 192, 12 + 14*i, True)
            matrix(prefix + 'down', 192, 576, 15 + 14*i, True)
        norm('out')
        for rotary in ('c91', 'c92'):
            field(rotary, 65 * 16 * 4)


def pack_dialogue(source: Path, splitter: Path, dest: Path) -> None:
    """PDK1 supplements PIN1 with full syllables, numeric keys and mixed input.

    This reads constants from the two verified Android models without running
    either graph. Quantize each convolution output channel like Projection.
    """
    import zlib

    data = memoryview(source.read_bytes())
    offset = 4 + 4095*2 + 3*4096*(128+4)
    if (len(data) <= offset + 4 or data[:4] != b'PIS1'
            or struct.unpack_from('<I', data, offset)[0] != len(data)-offset-4):
        raise ValueError('bad phonetic model')
    graph = data[offset+4:]
    tokens, = (bytes(v) for entry in _blobs(graph, 14)
               if [bytes(k) for k in _blobs(entry, 1)] == [b'prelude.spoken_rows']
               for v in _blobs(entry, 2))
    keys = tokens.decode('ascii').split(',')
    if (len(keys) != 642 or len(set(keys)) != 642 or keys[:8] != list('23456789')
            or any(not k.startswith('+') for k in keys[8:])):
        raise ValueError('unexpected phonetic key order')
    body = bytearray(struct.pack('<II', zlib.crc32(data[4:4+4095*2]), len(tokens)) + tokens)
    values = _initializers(graph)

    def field(name, size, skip=0):
        if len(values[name]) != size + skip:
            raise ValueError('unexpected dimensions of ' + name)
        body.extend(values[name][skip:])

    for suffix, stride in [('', 192), ('.scale', 4)]:
        field('emb.weight' + suffix, 642*stride, (4096+26)*stride)
    for layer in range(6):
        for tag, inp, out in [('qkv', 192, 576), ('out', 192, 192), ('down', 576, 192)]:
            prefix = f'spoken.layers.{layer}.{tag}.weight.'
            for name, rows, cols in [('a', 32, inp), ('b', out, 32)]:
                field(prefix + name, rows*cols)
                field(prefix + name + '.scale', rows*4)

    values = _initializers(memoryview(splitter.read_bytes()))
    field('table', 35*64*4)
    for i in range(7):
        rows, width = (64, 3) if i < 6 else (13, 1)
        stride = 64*width
        scales = []
        weights = values[f'w{i}']
        if len(weights) != rows*stride*4:
            raise ValueError('unexpected convolution dimensions')
        for row in struct.iter_unpack(f'<{stride}f', weights):
            scale = max(1e-9, *map(abs, row)) / 127
            scales.append(scale)
            # [output, input, kernel] -> [output, kernel, input]
            body.extend(round(x/scale) & 255 for k in range(width) for x in row[k::width])
        padding = -rows % 16
        body.extend(bytes(padding*stride))
        body.extend(struct.pack(f'<{rows}f', *scales))
        body.extend(bytes(padding*4))
        field(f'b{i}', rows*4)
        body.extend(bytes(padding*4))
    dest.write_bytes(struct.pack('<4sI', b'PDK1', zlib.crc32(body)) + body)
