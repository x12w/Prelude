"""把 Zinnia 手写模型（Tegaki handwriting-zh_CN.model，LGPL-2.1+）转成紧凑格式 hw.bin。

格式（小端）：b"PHW1", int nIdx, int[nIdx] 原特征下标(升序), int nChars,
每个字：byte 字节数 + UTF-8, float bias, int n, ushort[n] 压缩下标, half[n] 权重
"""
import struct, sys
import numpy as np

def main(src, dst):
    d = open(src, 'rb').read()
    n = struct.unpack('<I', d[8:12])[0]
    off = 12
    chars = []
    allidx = set()
    for _ in range(n):
        ch = d[off:off + 16].split(b'\0')[0]
        off += 16
        bias, = struct.unpack('<f', d[off:off + 4]); off += 4
        idx, val = [], []
        while True:
            i, v = struct.unpack('<if', d[off:off + 8]); off += 8
            if i == -1: break
            idx.append(i); val.append(v)
        allidx.update(idx)
        chars.append((ch, bias, idx, val))
    order = sorted(allidx)
    remap = {v: k for k, v in enumerate(order)}
    out = bytearray(b'PHW1')
    out += struct.pack('<i', len(order)) + struct.pack('<%di' % len(order), *order)
    out += struct.pack('<i', len(chars))
    for ch, bias, idx, val in chars:
        out += struct.pack('<B', len(ch)) + ch + struct.pack('<fi', bias, len(idx))
        out += np.array([remap[i] for i in idx], '<u2').tobytes()
        out += np.array(val, '<f2').tobytes()
    open(dst, 'wb').write(out)
    print(len(chars), 'chars', len(order), 'features', len(out), 'bytes')

if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2])
