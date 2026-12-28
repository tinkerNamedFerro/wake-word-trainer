#!/usr/bin/env python3
"""Write reference features from pymicro-features for the Kotlin port's test.

    python tools/make_golden_features.py core/src/test/resources

golden_audio.raw: int16 little endian. golden_features.bin: frames x 40 uint16.
"""

import sys
from pathlib import Path

import numpy as np
from pymicro_features import MicroFrontend

RATE = 16000


def signal() -> np.ndarray:
    rng = np.random.default_rng(7)
    t = np.arange(RATE) / RATE
    parts = [
        np.zeros(RATE // 4),
        rng.normal(0, 30, RATE // 2),  # quiet floor
        3000 * np.sin(2 * np.pi * (200 * t + 1800 * t * t)),  # sweep
        rng.normal(0, 9000, RATE // 2),  # loud noise
        np.clip(rng.normal(0, 40000, RATE // 4), -32768, 32767),  # clipping
        150 * np.sin(2 * np.pi * 440 * t),
        np.full(RATE // 8, -32768.0),
        np.zeros(RATE // 4),
    ]
    return np.concatenate(parts).round().astype("<i2")


def main():
    out = Path(sys.argv[1])
    audio = signal()
    data = audio.tobytes()
    frontend = MicroFrontend()
    frames = []
    pos = 0
    while pos + 320 <= len(data):
        result = frontend.process_samples(data[pos : pos + 320])
        pos += result.samples_read * 2
        if result.features:
            frames.append([int(round(v * 25.6)) for v in result.features])
    out.mkdir(parents=True, exist_ok=True)
    (out / "golden_audio.raw").write_bytes(data)
    np.array(frames, dtype="<u2").tofile(out / "golden_features.bin")
    print(f"{len(audio)} samples -> {len(frames)} frames, max {np.max(frames)}")


if __name__ == "__main__":
    main()
