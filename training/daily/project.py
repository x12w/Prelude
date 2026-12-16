"""Score shared character prefixes once in the e639cd7 Android graph.

Every attention layer, vocabulary ID and scalar parameter remains unchanged.
A position can attend only to itself and its ancestors. The projection runs
once per requested parent and returns only the requested transitions.
Neural.java also supports the old one-input model (including updates).
"""
import argparse
import hashlib
from pathlib import Path

import numpy as np
import onnx
from onnx import helper, numpy_helper, TensorProto


ORIGINAL = '050d41a537ca1faa470c5df213e954f019470e6806be62a58b7dda8b7302914d'


def rewrite(raw):
    if hashlib.sha256(raw).hexdigest() != ORIGINAL:
        raise ValueError('expected the original Android prediction/candidates.onnx at e639cd7')
    model = onnx.load_from_string(raw)
    g = model.graph
    mm, log = g.node[-2:]
    weights = {w.name: w for w in g.initializer}
    token, output = weights['m.tok.weight'], weights[mm.input[1]]
    if (mm.op_type != 'MatMul' or log.op_type != 'LogSoftmax' or mm.output[0] != log.input[0]
            or not np.array_equal(numpy_helper.to_array(token).T, numpy_helper.to_array(output))):
        raise ValueError('unexpected projection')
    # The original mask and position indices are slices for a single chain.
    # A node in a prefix tree has the same position as in its own chain.
    masks = {f'/m/blocks.{i}/Add' for i in range(4)}
    for node in g.node:
        if node.name == '/m/pos/Gather':
            node.input[1] = 'depth'
        elif node.name in masks:
            if node.op_type != 'Add' or 'Slice' not in node.input[1]:
                raise ValueError('unexpected attention mask')
            node.input[1] = 'mask'
            masks.remove(node.name)
    # Discard only the now unused index and mask computations.
    needed, keep = {mm.input[0]}, []
    for node in reversed(g.node[:-2]):
        if needed.intersection(node.output):
            keep.append(node)
            needed.update(node.input)
    if masks or not {'depth', 'mask'} <= needed:
        raise ValueError('incomplete conversion of the position and mask inputs')
    del g.node[:]
    g.node.extend(reversed(keep))
    log.output[0] = 'dense'
    g.initializer.append(numpy_helper.from_array(np.array([-1], dtype=np.int64), name='flat'))
    g.node.extend([
        helper.make_node('Gather', [mm.input[0], 'positions'], ['selected'], axis=1),
        helper.make_node('Transpose', [token.name], [output.name], perm=[1, 0]),
        helper.make_node('MatMul', ['selected', output.name], list(mm.output)),
        log,
        helper.make_node('Reshape', ['dense','flat'], ['scores']),
        helper.make_node('Gather', ['scores','targets'], ['logprobs']),
    ])
    g.initializer.remove(output)
    spec = helper.make_tensor_value_info
    g.input.extend([spec('depth',TensorProto.INT64,['seq']),
                    spec('mask',TensorProto.FLOAT,['seq','seq']),
                    spec('positions',TensorProto.INT64,['steps']),
                    spec('targets',TensorProto.INT64,['edges'])])
    g.output[0].CopyFrom(spec('logprobs',TensorProto.FLOAT,['edges']))
    onnx.checker.check_model(model)
    return model.SerializeToString()


def verify(raw, selected):
    import onnxruntime as ort
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    opts.inter_op_num_threads = 1

    def session(data):
        return ort.InferenceSession(data, opts, providers=['CPUExecutionProvider'])

    old, new = session(raw), session(selected)
    rng = np.random.default_rng(811934)
    largest = 0.
    count = 0
    for n in range(1,33):
        for batch in (1,4,16):
            x = rng.integers(3,4264,(batch,n),dtype=np.int64)
            x[:,0] = 2
            full = old.run(None,{'ids':x})[0]
            for positions in (np.arange(n),np.array([n-1]),np.arange(max(0,n-7),max(1,n-1))):
                expected = full[:,positions,:]
                targets = np.arange(expected.size,dtype=np.int64)
                feed = dict(ids=x, positions=positions.astype(np.int64), depth=np.arange(n,dtype=np.int64),
                            targets=targets, mask=np.triu(np.full((n,n),-1e4,dtype='f4'),1))
                actual = new.run(None,feed)[0].reshape(expected.shape)
                np.testing.assert_allclose(actual,expected,atol=.0001,rtol=0,equal_nan=False)
                if not np.isfinite(actual).all():
                    raise ValueError('non-finite projection')
                largest = max(largest,float(np.abs(actual-expected).max()))
                count += actual.size
    # Compare branched queries with separate calls on the original graph.
    # A triangular mask alone would incorrectly expose siblings to each other.
    for shared, branches, length in [(1, 16, 7), (20, 10, 12), (31, 3, 1)]:
        n = shared + branches*length
        x = rng.integers(3, 4264, n, dtype=np.int64)
        x[0] = 2
        chains = [list(range(shared)) + list(range(start, start + length))
                  for start in range(shared, n, length)]
        mask = np.full((n, n), -1e4, dtype='f4')
        depth = np.zeros(n, dtype=np.int64)
        for path in chains:
            for j, p in enumerate(path):
                depth[p] = j
                mask[p, path[:j+1]] = 0
        baseline = old.run(None, {'ids': x[chains]})[0]
        positions = rng.permutation(np.arange(shared-1, n, dtype=np.int64))
        # Query multiple labels for a parent, including the highest probability.
        rows = np.vstack([baseline[0, shared-1],
                          baseline[:, shared:].reshape(-1, 4264)])[positions-shared+1]
        labels = rng.integers(0, 4264, (len(rows), 7), dtype=np.int64)
        labels[:, 0] = rows.argmax(axis=1)
        expected = np.take_along_axis(rows, labels, axis=1).ravel()
        targets = (np.arange(len(rows), dtype=np.int64)[:, None]*4264 + labels).ravel()
        actual, = new.run(None, dict(ids=x[None, :], mask=mask, depth=depth,
                                     positions=positions, targets=targets))
        np.testing.assert_allclose(actual, expected, atol=.0001, rtol=0, equal_nan=False)
        largest = max(largest, float(np.abs(actual-expected).max()))
        count += actual.size
    print(f'{count} scores checked, max_abs_error={largest:.9g}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('original',type=Path)
    parser.add_argument('output',type=Path)
    a = parser.parse_args()
    raw = a.original.read_bytes()
    selected = rewrite(raw)
    verify(raw,selected)
    a.output.write_bytes(selected)
