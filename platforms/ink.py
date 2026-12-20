"""Pack the fixed, quantized Android HwCnn graph for the offline desktop reader.

No Python ONNX runtime or platform-specific DLL needed at install time.  The
layer order, pooling, zero points and matrix transposes are verified against
this snapshot only.  A different graph must pass the reference test first.
"""
import hashlib
import math
import struct

if __package__:
    from .words import _blobs
else:
    from words import _blobs


def checked(path, expected):
    raw = path.read_bytes()
    if hashlib.sha256(raw).hexdigest() != expected:
        raise ValueError('Unsupported handwriting model or alphabet: ' + str(path))
    return raw


def build(models, dest):
    graph, = _blobs(memoryview(checked(models / 'hwcnn.onnx',
        'e92f44237330fe89accf86768964ef310ac0d87528f7008320d07154b17a0937')), 7)
    alphabet = checked(models / 'hwcnn_chars.txt',
        '96cbde971dfde8d4650d9516dec2e98bdc7876705243e983a32967d6951ce195')
    tensors = {}
    for tensor in _blobs(graph, 5):
        name = next(_blobs(tensor, 8)).tobytes().decode()
        tensors[name] = bytes(next(_blobs(tensor, 9), None) or next(_blobs(tensor, 4), b''))

    output = bytearray(b'PHC1' + alphabet)

    def layer(weight, bias, result, inputs, channels, conv=False, transpose=False):
        n = inputs * (9 if conv else 1)
        kernel = tensors[weight + '_quantized']
        offsets = tensors[bias + '_quantized']
        scales = struct.unpack('<%df' % channels, tensors[bias + '_quantized_scale'])
        divisor, = struct.unpack('<f', tensors[result + '_scale'])
        if (len(kernel) != n * channels or len(offsets) != channels * 4 or
                not math.isfinite(divisor) or divisor <= 0 or
                not all(math.isfinite(s) and s > 0 for s in scales)):
            raise ValueError('Unsupported handwriting layer: ' + weight)
        output.extend(offsets)
        output.extend(struct.pack('<%df' % channels, *(s / divisor for s in scales)))
        if conv:
            # OIHW -> OHWI so each padded 3x3 patch is a contiguous dot product.
            for i in range(0, len(kernel), n):
                for p in range(9):
                    output.extend(kernel[i + p:i + n:9])
        elif transpose:
            for i in range(channels):
                output.extend(kernel[i::channels])
        else:
            output.extend(kernel)

    last = 1
    for i, (block, channels) in enumerate(zip((0, 1, 3, 4, 6, 7, 9, 10),
                                               (32, 32, 64, 64, 128, 128, 256, 256))):
        layer(f'onnx::Conv_{93 + 3*i}', f'onnx::Conv_{94 + 3*i}',
              f'/m/f/f.{block}/f.{block}.2/Relu_output_0', last, channels, conv=True)
        last = channels
    layer('MatMulBnFusion_GemmB_onnx::MatMul_116', 'MatMulBnFusion_GemmBias',
          '/m/emb/emb.3/Relu_output_0', 1024, 256, transpose=True)
    layer('m.fc.weight', 'm.fc.bias', '/m/fc/Gemm_output_0', 256, 6763)
    dest.write_bytes(output)
