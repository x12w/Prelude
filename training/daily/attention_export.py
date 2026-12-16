"""Export a causal scorer. Its fixed graph is only for bundled assets.

There is one shared embedding/output matrix. The wider Mandarin model can
keep it in int8 at runtime and only dequantize the requested input rows.
No candidate search or user data are part of this graph.
"""
import math
import struct

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper
import torch


def save_rotary(model, folder):
    """Preserve ONNX constants that are deliberately absent from state_dict.

    CPU-only and CUDA builds of torch can round sin/cos differently even
    when both evaluate on CPU. Keep the exact float32 tables in the run,
    outside the Android assets and any downloadable language archive.
    """
    np.save(folder/'rotary.npy', torch.stack((model.cos,model.sin)).cpu().numpy(), allow_pickle=False)


def restore_rotary(model, folder):
    path = folder/'rotary.npy'
    if not path.is_file():
        return  # Legacy checkpoints can still use the original torch build.
    value = np.load(path, allow_pickle=False)
    expected = torch.stack((model.cos,model.sin)).cpu().numpy()
    if (value.dtype != np.float32 or value.shape != expected.shape or
            not np.allclose(value,expected,rtol=0,atol=np.finfo(np.float32).eps)):
        raise ValueError('invalid or incompatible rotary constants')
    model.cos.copy_(torch.from_numpy(value[0]))
    model.sin.copy_(torch.from_numpy(value[1]))


def rounded_output(_module, _args, value):
    """Torch reference for a projection using two base-128 digits per activation."""
    step = value.abs().amax(dim=-1,keepdim=True).clamp(min=1.e-8)/(64.*128)
    return (value/step).round()*step


@torch.no_grad()
def export(model, paths=False, integer_output=False):
    if integer_output and not paths:
        raise ValueError('the integer readout is for the shared Mandarin graph')
    layers, constants, params = [], [], {}

    def constant(array, name=None):
        tag = name or 'c' + str(len(constants))
        constants.append(numpy_helper.from_array(np.asarray(array), name=tag))
        return tag

    def op(kind, *args, **kwargs):
        output='v'+str(len(layers))
        if integer_output:
            kwargs['name'] = output
        layers.append(helper.make_node(kind,list(args),[output],**kwargs))
        return output

    # Supply a single per-row scale for both embedding lookup and output.
    for k, parameter in model.named_parameters():
        a = parameter.detach().cpu().numpy()
        if a.ndim == 1:
            params[k] = constant(a,k)
            continue
        scale = np.maximum(np.abs(a).max(1),1e-8) / np.float32(127.)
        byte = np.rint(a / scale[:,None]).clip(-127,127).astype('i1')
        parameter.copy_(torch.from_numpy(byte.astype('f4')*scale[:,None]))
        if integer_output and k=='emb.weight':
            params[k] = constant(byte,k)
            params['emb.transposed'] = op('Transpose',params[k],perm=[1,0])
            params['emb.scales'] = constant(scale)
            continue
        # Expand one weight matrix at a time in the wider Mandarin network.
        # The smaller graphs use constant folding at session creation.
        if integer_output:
            params[k] = op('DequantizeLinear',constant(byte,k),constant(scale),axis=0)
            continue
        params[k] = op('Mul',op('Cast',constant(byte,k),to=TensorProto.FLOAT),
                       constant(scale[:,None]))

    def dense(x, name):
        z = op('Gemm',x,params[name+'.weight'],transB=1)
        if name+'.bias' in params:
            z = op('Add',z,params[name+'.bias'])
        return z

    def norm(x,name):
        return op('LayerNormalization',x,params[name+'.weight'],params[name+'.bias'],epsilon=1e-5)

    width = model.width
    limit = model.window+1
    lexical = getattr(model,'suffixes',None) is not None
    chars = op('Gather','ids',constant(np.int64(0)),axis=1) if lexical or paths else 'ids'
    key_model = getattr(model,'key_mode',False)
    if key_model:
        if lexical or paths:
            raise ValueError('unexpected key features')
        chars = op('Gather','ids',constant(np.int64(0)),axis=0)
    if paths:
        # Each trie node sees the shared history and its own ancestors.
        # Rotary positions are depths. Siblings must not affect one another.
        assert model.size == 16384 and model.window == 64
        pos = op('Gather','ids',constant(np.int64(-1)),axis=1)
        cos, sin = [op('Gather',constant(t.numpy()),pos) for t in (model.cos,model.sin)]
        mask = 'mask'
    else:
        length = op('Shape',chars)
        end = op('Concat',length,length,axis=0)
        mat = np.triu(np.full((limit,limit),-1.e4,dtype='f4'),1)
        mask = op('Slice',constant(mat),constant([0,0]),end)
        cos, sin = [op('Slice',constant(t.numpy()),constant([0]),length,constant([0]))
                    for t in (model.cos,model.sin)]

    def rotation(x, d):
        lo = op('Slice',x,constant([0]),constant([d//2]),constant([2]))
        hi = op('Slice',x,constant([d//2]),constant([d]),constant([2]))
        a = op('Sub',op('Mul',lo,cos),op('Mul',hi,sin))
        b = op('Add',op('Mul',lo,sin),op('Mul',hi,cos))
        return op('Concat',a,b,axis=2)

    def scalar(v):
        return constant(np.float32(v))

    def embed(tokens):
        if not integer_output:
            return op('Gather',params['emb.weight'],tokens)
        rows = op('Gather',params['emb.weight'],tokens,axis=0)
        scale = op('Unsqueeze',op('Gather',params['emb.scales'],tokens),constant([1]))
        return op('Mul',op('Cast',rows,to=TensorProto.FLOAT),scale)

    def project(x):
        # Scale each output position independently. A sibling branch cannot
        # affect its logits. Each unsigned digit is in [0,128], so even two
        # products with int8 weights fit a signed 16-bit intermediate.
        model.out.register_forward_hook(rounded_output)
        peak = op('ReduceMax',op('Abs',x),axes=[1],keepdims=1)
        step = op('Div',op('Max',peak,scalar(1e-8)),scalar(64))
        a = op('Div',x,step)
        high = op('Round',a)
        high_byte = op('Cast',op('Add',high,scalar(64)),to=TensorProto.UINT8)
        low = op('Round',op('Mul',op('Sub',a,high),scalar(128)))
        low_byte = op('Cast',op('Add',low,scalar(64)),to=TensorProto.UINT8)
        both = op('Concat',high_byte,low_byte,axis=0)
        result = op('MatMulInteger',both,params['emb.transposed'],constant(np.uint8(64)),constant(np.int8(0)))
        rows = op('Reshape',result,constant([2,-1,model.size]))
        lower = op('Cast',op('Gather',rows,constant(np.int64(1))),to=TensorProto.FLOAT)
        upper = op('Cast',op('Gather',rows,constant(np.int64(0))),to=TensorProto.FLOAT)
        total = op('Add',upper,op('Mul',lower,scalar(1./128)))
        return op('Mul',op('Mul',total,step),params['emb.scales'])

    h = embed(chars)
    if lexical:
        term = op('Gather','ids',constant(np.int64(1)),axis=1)
        extra = embed(term)
        h = op('Add',h,op('Mul',scalar(model.word_share),op('Sub',extra,h)))
    h = op('Mul',h,scalar(math.sqrt(width)))
    for i, layer in enumerate(model.layers):
        d = layer.size
        name = 'layers.%d.' % i
        qkv = dense(norm(h,name+'norm'),name+'qkv')
        joined = op('Reshape',qkv,constant([-1,3,layer.heads,d]))
        q,k,v = [op('Transpose',op('Gather',joined,constant(j),axis=1),perm=[1,0,2])
                 for j in (0,1,2)]
        q = op('Mul',rotation(q,d),scalar(1/math.sqrt(d)))
        k = op('Transpose',rotation(k,d),perm=[0,2,1])
        weights = op('Softmax',op('Add',op('MatMul',q,k),mask),axis=-1)
        z = op('Transpose',op('MatMul',weights,v),perm=[1,0,2])
        h = op('Add',h,dense(op('Reshape',z,constant([-1,width])),name+'out'))
        x = dense(norm(h,name+'ffnorm'),name+'up')
        # PyTorch's tanh approximation of GELU.
        x3 = op('Mul',op('Mul',x,x),x)
        z = op('Mul',scalar(math.sqrt(2/math.pi)),op('Add',x,op('Mul',scalar(.044715),x3)))
        z = op('Mul',op('Mul',scalar(.5),x),op('Add',scalar(1),op('Tanh',z)))
        h = op('Add',h,dense(z,name+'down'))

    if paths:
        count = op('Shape','choices',start=0,end=1)
        last = op('Slice',h,op('Neg',count),constant([2**31-1]),constant([0]))
    else:
        last = op('Gather',h,constant([-1]))
    if key_model:
        logits = dense(norm(last,'out'),'head')
        pin,eng,digits = [op('Slice',logits,constant([a]),constant([b]),constant([1]))
                          for a,b in [(0,26),(26,52),(52,60)]]
        mode = op('Gather',chars,constant(np.int64(0)))
        numeric = op('Equal',mode,constant(np.int64(3)))
        letters = op('Where',op('Equal',mode,constant(np.int64(2))),eng,pin)
        score = op('Concat',op('Where',numeric,scalar(-10000.),letters),
                   op('Where',numeric,digits,scalar(-10000.)),axis=1)
    else:
        x = norm(last,'out')
        logits = project(x) if integer_output else dense(x,'emb')
        score = op('Slice',logits,constant([2]),constant([model.size]),constant([1]))
        score = op('Add',score,params['bias'])
    value = helper.make_tensor_value_info
    if paths:
        # Normalize over the complete vocabulary before returning only the
        # requested edges. A regular next-word lookup requests every label.
        layers.append(helper.make_node('GatherElements',[op('Softmax',score,axis=-1),'choices'],
                                       ['probabilities'],axis=1))
        inputs = [value('ids',TensorProto.INT64,['tokens',3 if lexical else 2]),
                  value('mask',TensorProto.FLOAT,['tokens','tokens']),
                  value('choices',TensorProto.INT64,['states','labels'])]
        shape = ['states','labels']
    else:
        layers.append(helper.make_node('Softmax',[score],['probabilities'],axis=-1))
        inputs = [value('ids',TensorProto.INT64,['tokens',2] if lexical else ['tokens'])]
        shape = [1,model.size-2]
        if key_model:
            inputs = [value('ids',TensorProto.INT64,[1,'tokens'])]
            shape = [1,34]
    graph = helper.make_graph(layers,'daily_attention',inputs,
                              [value('probabilities',TensorProto.FLOAT,shape)],initializer=constants)
    onnx_model = helper.make_model(graph,ir_version=9,opset_imports=[helper.make_opsetid('',17)])
    if key_model:
        # ORT 1.20 derives fused node names from the original graph.
        for index, node in enumerate(onnx_model.graph.node):
            node.name = 'key'+str(index)
    onnx.checker.check_model(onnx_model)
    data = onnx_model.SerializeToString()
    if key_model:
        return data
    return struct.pack('>4s3I', b'PLQ3' if paths else b'PLQ2' if lexical else b'PLQ1',
                       model.size,model.window,len(data))+data


@torch.no_grad()
def verify(model, data):
    import onnxruntime as ort
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    # More aggressive graph fusion can requantize the output product and
    # change scores. Android uses the same constant-folding level.
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC
    session = ort.InferenceSession(data[16:],options,providers=['CPUExecutionProvider'])
    rng = np.random.default_rng(61018)
    err = 0.
    for n in [0,1,2,7,15,23,31,32,model.window-1,model.window]:
        x = rng.integers(1,model.size,size=n+1,dtype='int64')
        x[0]=0
        if model.suffixes is not None and n>=2:
            terms = model.suffixes.keys2[model.suffixes.labels2>1]
            token = int(terms[n%len(terms)])
            x[-2:] = token//16384, token%16384
        y = model(torch.from_numpy(x)[None,:])[0,-1].softmax(-1).numpy()
        if model.suffixes is not None:
            h = model.suffixes(torch.from_numpy(x)[None,:]).numpy()[0]
            x = np.stack([x,h],axis=1)
        if data[:4]==b'PLQ3':
            ids = np.column_stack((x,np.arange(n+1,dtype='int64')))
            feed = {'ids':ids,'mask':np.triu(np.full((n+1,n+1),-1.e4,dtype='f4'),1),
                    'choices':np.arange(model.size-2,dtype='int64')[None,:]}
        else:
            feed = {'ids':x}
        z = session.run(None,feed)[0][0]
        err = max(err,float(np.max(np.abs(y-z))))
        np.testing.assert_allclose(y,z,atol=8.e-6,rtol=2.e-4)
    print('ONNX positions agree, maximum absolute probability error',err,flush=True)
    if data[:4]==b'PLQ3':
        verify_paths(model,session,rng)


@torch.no_grad()
def verify_paths(model,session,rng):
    """Match separate forward passes across shared, nested and interleaved branches."""
    for length in (1, 8, 16, 40):
        parents = list(range(-1,length))
        for offset in (0,1,2,0,4,1,3,6,8,0,10,11,2,4,13,14):
            parents.append(length+offset)
        chars = rng.integers(1,model.size,len(parents),dtype='int64')
        chars[0] = 0
        n = len(parents)
        mask = np.full((n,n),-1.e4,dtype='f4')
        choices = rng.integers(0,model.size-2,(n-length,12),dtype='int64')
        ids, expected, histories = [], [], []
        for i, parent in enumerate(parents):
            line = ([] if parent==-1 else histories[parent])+[i]
            histories.append(line)
            mask[i,line] = 0
            x = torch.from_numpy(chars[line])[None,:]
            row = [int(chars[i])]
            if model.suffixes is not None:
                row.append(int(model.suffixes(x)[0,-1]))
            ids.append(row+[len(line)-1])
            if i>=length:
                p = model(x)[0,-1].softmax(-1).numpy()
                choices[i-length,0] = p.argmax()
                expected.append(p[choices[i-length]])
        feed = dict(ids=np.array(ids,dtype='int64'), mask=mask, choices=choices)
        actual = session.run(None,feed)[0]
        np.testing.assert_allclose(actual,expected,atol=8.e-6,rtol=2.e-4)
    print('Shared branches agree with separate predictions',flush=True)


if __name__ == '__main__':
    from attention import Attention
    torch.set_num_threads(1)
    torch.manual_seed(841521)
    with torch.no_grad():
        net = Attention().eval()
        blob = export(net)
        print('bytes',len(blob))
        verify(net,blob)
