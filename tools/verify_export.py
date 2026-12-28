#!/usr/bin/env python3
"""Run an exported model the way the DSP path does and compare with the trainer.

    python tools/verify_export.py <run-dir> <file.wav> [--wwt cli/build/install/wwt/bin/wwt]

Streams pymicro-features through model.tflite with TensorFlow's interpreter and
checks the probabilities against the Kotlin float model that produced it.
"""

import argparse
import subprocess
import sys
import wave
from pathlib import Path

import numpy as np
import tensorflow as tf
from pymicro_features import MicroFrontend


def features(path: Path) -> np.ndarray:
    with wave.open(str(path)) as w:
        data = w.readframes(w.getnframes())
    frontend = MicroFrontend()
    out, pos = [], 0
    while pos + 320 <= len(data):
        result = frontend.process_samples(data[pos : pos + 320])
        pos += result.samples_read * 2
        if result.features:
            out.append(result.features)
    return np.array(out, dtype=np.float32)


def stream(model: Path, frames: np.ndarray) -> np.ndarray:
    interpreter = tf.lite.Interpreter(model_path=str(model))
    interpreter.allocate_tensors()
    inp, out = interpreter.get_input_details()[0], interpreter.get_output_details()[0]
    scale, zero = inp["quantization"]
    stride = inp["shape"][1]
    probs = []
    for i in range(0, len(frames) - stride + 1, stride):
        q = np.clip(np.round(frames[i : i + stride] / scale + zero), -128, 127).astype(np.int8)
        interpreter.set_tensor(inp["index"], q[None])
        interpreter.invoke()
        o_scale, o_zero = out["quantization"]
        probs.append((int(interpreter.get_tensor(out["index"])[0][0]) - o_zero) * o_scale)
    return np.array(probs)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("run", type=Path)
    ap.add_argument("wav", type=Path)
    ap.add_argument("--wwt", default="cli/build/install/wwt/bin/wwt")
    args = ap.parse_args()

    dsp = stream(args.run / "model.tflite", features(args.wav))
    # the trainer's windows, one frame later, line up with stream output 67 onwards
    text = subprocess.run(
        [args.wwt, "scores", "--model", str(args.run / "weights.wwm"), "--wav", str(args.wav), "--skip-frames", "1"],
        check=True, capture_output=True, text=True,
    ).stdout
    ours = np.array([float(v) for v in text.split()])
    n = min(len(ours), len(dsp) - 67)
    a, b = ours[:n], dsp[67 : 67 + n]
    diff = np.abs(a - b)
    agree = np.mean((a > 0.5) == (b > 0.5))
    print(f"{n} outputs: mean |diff| {diff.mean():.4f}, 99th {np.quantile(diff, 0.99):.4f}, max {diff.max():.4f}")
    print(f"same side of 0.5: {agree:.2%}; peaks: trainer {a.max():.3f}, tflite {b.max():.3f}")
    sys.exit(0 if diff.mean() < 0.02 and agree > 0.98 else 1)


if __name__ == "__main__":
    main()
