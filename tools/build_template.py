#!/usr/bin/env python3
"""Build the streaming int8 TFLite *template* that the phone fills with weights.

The graph comes from microWakeWord's own MixedNet code and converter, so it has
exactly the ops the DSP loader accepts. The weights in the template are random;
patchmap.json says where each weight and quantisation value lives in the file.
Run once on the PC; the output is committed under app/src/main/assets, where
core's tests read it too.

    python tools/build_template.py --out app/src/main/assets --seed 1

Needs: tensorflow, numpy, microwakeword (see tools/requirements.txt).
"""

import argparse
import hashlib
import json
import shutil
import tempfile
from pathlib import Path
from types import SimpleNamespace

import numpy as np
import tensorflow as tf
from microwakeword import mixednet, utils
from microwakeword.layers import modes
from tensorflow.lite.python import schema_py_generated as schema

# microWakeWord notebook defaults. Kotlin's ModelSpec must say the same.
FIRST_CONV_FILTERS = 32
FIRST_CONV_KERNEL = 5
STRIDE = 3
MIXCONV_KERNELS = "[5], [7,11], [9,15], [23]"
POINTWISE = "64,64,64,64"
FRAMES = 204  # 50 output steps + the frames "valid" padding drops
FEATURES = 40


def flags():
    return SimpleNamespace(
        pointwise_filters=POINTWISE,
        residual_connection="0,0,0,0",
        repeat_in_block="1,1,1,1",
        mixconv_kernel_sizes=MIXCONV_KERNELS,
        max_pool=0,
        first_conv_filters=FIRST_CONV_FILTERS,
        first_conv_kernel_size=FIRST_CONV_KERNEL,
        spatial_attention=0,
        pooled=0,
        stride=STRIDE,
    )


def build(seed: int) -> bytes:
    tf.keras.utils.set_random_seed(seed)
    model = mixednet.model(flags(), shape=(FRAMES, FEATURES), batch_size=1)

    rng = np.random.default_rng(seed)
    # Give every weight, bias and BN statistic a distinct non-zero value: the
    # converter drops all-zero biases and could share identical buffers, and the
    # phone needs a private slot for each one.
    for w in model.weights:
        name = w.path if hasattr(w, "path") else w.name
        shape = tuple(w.shape)
        if "gamma" in name or "moving_variance" in name:
            w.assign(rng.uniform(0.8, 1.2, size=shape))
        elif "state" in name:
            continue
        else:
            w.assign(rng.uniform(0.01, 0.06, size=shape) * rng.choice([-1.0, 1.0], size=shape))

    class Audio:
        def get_data(self, *_args, **_kwargs):
            # random features spanning the frontend's range, only to calibrate
            return (rng.uniform(0.0, 26.0, size=(8, FRAMES, FEATURES)).astype(np.float32), None, None)

    with tempfile.TemporaryDirectory() as tmp:
        config = {"train_dir": tmp, "stride": STRIDE, "spectrogram_length": FRAMES}
        utils.convert_model_saved(model, config, "stream_state_internal", modes.Modes.STREAM_INTERNAL_STATE_INFERENCE)
        utils.convert_saved_model_to_tflite(
            config,
            Audio(),
            str(Path(tmp) / "stream_state_internal"),
            tmp + "/out",
            "model.tflite",
            quantize=True,
        )
        data = (Path(tmp) / "out" / "model.tflite").read_bytes()
        shutil.rmtree(Path(tmp) / "out")
    return data


# Ops whose outputs share their input's quantisation.
PASS_THROUGH = {"RESHAPE", "CONCATENATION", "SPLIT_V", "STRIDED_SLICE"}
# Ops that hold trained weights: inputs are (data, weights, bias).
WEIGHTED = {"CONV_2D": "conv", "DEPTHWISE_CONV_2D": "depthwise", "FULLY_CONNECTED": "dense"}


def patch_map(data: bytes) -> dict:
    """Byte offsets of every weight, bias and quantisation value in the file."""
    buf = bytearray(data)
    base = np.frombuffer(buf, np.uint8).__array_interface__["data"][0]

    def offset(array):
        return int(array.__array_interface__["data"][0] - base)

    model = schema.Model.GetRootAs(buf, 0)
    names = {v: k for k, v in schema.BuiltinOperator.__dict__.items() if not k.startswith("_")}
    graph = model.Subgraphs(0)

    def tensor(i):
        return graph.Tensors(i)

    def data_offset(i):
        b = model.Buffers(tensor(i).Buffer())
        raw = b.DataAsNumpy()
        return offset(raw), int(raw.size)

    def scales(i):
        q = tensor(i).Quantization()
        return q.ScaleAsNumpy(), q.ZeroPointAsNumpy()

    parent = {}

    def find(x):
        parent.setdefault(x, x)
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    def union(a, b):
        parent[find(a)] = find(b)

    handles = {}  # var handle tensor -> first data tensor seen for that variable
    weighted = []
    for k in range(graph.OperatorsLength()):
        op = graph.Operators(k)
        kind = names[model.OperatorCodes(op.OpcodeIndex()).BuiltinCode()]
        ins = [op.Inputs(j) for j in range(op.InputsLength())]
        outs = [op.Outputs(j) for j in range(op.OutputsLength())]
        if kind in PASS_THROUGH:
            # concat joins all its inputs; the others have one data input
            data_ins = ins if kind == "CONCATENATION" else ([ins[1]] if kind == "SPLIT_V" and tensor(ins[0]).ShapeLength() == 0 else [ins[0]])
            for i in data_ins:
                for o in outs:
                    union(i, o)
        elif kind in ("READ_VARIABLE", "ASSIGN_VARIABLE"):
            value = outs[0] if kind == "READ_VARIABLE" else ins[1]
            if ins[0] in handles:
                union(handles[ins[0]], value)
            else:
                handles[ins[0]] = value
        elif kind in WEIGHTED:
            weighted.append((kind, ins, outs[0]))

    input_tensor = graph.Inputs(0)
    groups = {}

    def group_of(i):
        root = find(i)
        if root == find(input_tensor):
            return "input"
        return groups.setdefault(root, {"name": f"g{len(groups) + 1}", "signed": False, "tensors": []})["name"]

    layers = []
    counters = {}
    for kind, ins, out in weighted:
        x, w = ins[0], ins[1]
        bias = ins[2] if len(ins) > 2 else -1
        if bias < 0:
            raise SystemExit(f"{kind} has no bias tensor to patch")
        role = WEIGHTED[kind]
        counters[role] = counters.get(role, 0) + 1
        shape = [int(v) for v in tensor(w).ShapeAsNumpy()]
        w_off, w_len = data_offset(w)
        b_off, b_len = data_offset(bias)
        w_scale, w_zero = scales(w)
        b_scale, _ = scales(bias)
        if np.any(w_zero != 0):
            raise SystemExit("weights are expected to be symmetric")
        channels = 1 if role == "dense" else (shape[3] if role == "depthwise" else shape[0])
        if len(w_scale) != channels or len(b_scale) != channels or w_len != int(np.prod(shape)) or b_len != 4 * channels and role != "dense":
            raise SystemExit(f"unexpected layout for {role}{counters[role]}: {shape} scales={len(w_scale)} bias={b_len}")
        layers.append(
            {
                "name": f"{role}{counters[role]}",
                "kind": role,
                "shape": shape,
                "weightOffset": w_off,
                "weightScaleOffset": offset(w_scale),
                "biasOffset": b_off,
                "biasScaleOffset": offset(b_scale),
                "channels": channels,
                "inGroup": group_of(x),
                "outGroup": group_of(out),
            }
        )

    # The dense logit and depthwise outputs can be negative; relu outputs cannot.
    signed_names = {l["outGroup"] for l in layers if l["kind"] in ("depthwise", "dense")}

    # LOGISTIC and QUANTIZE have fixed output scales, so they need no group.
    for i in range(graph.TensorsLength()):
        root = find(i)
        if root in groups and tensor(i).Quantization() is not None and tensor(i).Quantization().ScaleLength() == 1:
            groups[root]["tensors"].append(i)

    out_groups = []
    used = {}
    for g in groups.values():
        scale_offsets, zero_offsets = [], []
        for i in g["tensors"]:
            s, z = scales(i)
            for off in (offset(s), offset(z)):
                if used.setdefault(off, g["name"]) != g["name"]:
                    raise SystemExit("two activation groups share a quantisation vector")
            scale_offsets.append(offset(s))
            zero_offsets.append(offset(z))
        out_groups.append(
            {
                "name": g["name"],
                "signed": g["name"] in signed_names,
                "scaleOffsets": sorted(set(scale_offsets)),
                "zeroOffsets": sorted(set(zero_offsets)),
            }
        )

    in_scale, in_zero = scales(input_tensor)
    return {
        "templateBytes": len(data),
        "templateSha256": hashlib.sha256(data).hexdigest(),
        "inputScale": float(in_scale[0]),
        "inputZero": int(in_zero[0]),
        "layers": layers,
        "groups": out_groups,
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--seed", type=int, default=1)
    args = ap.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    data = build(args.seed)
    (args.out / "template.tflite").write_bytes(data)
    mapping = patch_map(data)
    (args.out / "patchmap.json").write_text(json.dumps(mapping, indent=1) + "\n")
    print(f"template.tflite: {len(data)} bytes, {len(mapping['layers'])} layers, {len(mapping['groups'])} activation groups")


if __name__ == "__main__":
    main()
