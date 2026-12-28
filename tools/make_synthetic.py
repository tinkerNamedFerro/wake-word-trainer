#!/usr/bin/env python3
"""A synthetic dataset from espeak-ng voices, to test the pipeline end to end.

    python3 tools/make_synthetic.py <out-dir>

Not training data for a real model: robot voices say nothing about how a person
sounds. Needs espeak-ng and ffmpeg.
"""

import json
import random
import subprocess
import sys
import wave
from array import array
from pathlib import Path

RATE = 16000
VOICES = ["en-us", "en-gb", "en-au", "en-gb-scotland", "en-us+f3", "en-gb+f4", "en-us+m3", "en-gb+m5"]
SENTENCES = [
    "the weather is lovely today and the garden needs water",
    "please pass the butter and close the window",
    "we should leave early to avoid the traffic on the bridge",
    "I need to restart my computer before the meeting",
    "the commuter train was late again this morning",
    "she can compute the total without any help",
    "come here and have a look at this photograph",
    "complete the form and send it back on Friday",
    "he bought a new camera for the holiday",
    "the computer in the study is still switched on",
]


def speak(text: str, voice: str, speed: int, pitch: int) -> array:
    wav = subprocess.run(
        ["espeak-ng", "-v", voice, "-s", str(speed), "-p", str(pitch), "--stdout", text],
        check=True, capture_output=True,
    ).stdout
    raw = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", "-", "-ac", "1", "-ar", str(RATE), "-f", "s16le", "-"],
        input=wav, check=True, capture_output=True,
    ).stdout
    a = array("h", raw)
    # trim espeak's own silence
    loud = [i for i, v in enumerate(a) if abs(v) > 300]
    return a[loud[0] : loud[-1] + 1] if loud else a


def quiet(rng, seconds: float, level: int = 40) -> array:
    return array("h", (int(rng.gauss(0, level)) for _ in range(int(seconds * RATE))))


def main():
    out = Path(sys.argv[1])
    (out / "audio").mkdir(parents=True, exist_ok=True)
    rng = random.Random(3)
    recordings = []

    def save(name, kind, mode, audio, segments):
        with wave.open(str(out / "audio" / f"{name}.wav"), "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(RATE)
            w.writeframes(audio.tobytes())
        recordings.append(
            {"id": name, "kind": kind, "mode": mode, "durationMs": len(audio) * 1000 // RATE, "segments": segments}
        )

    def spam(name, kind, texts):
        audio = quiet(rng, 1.0)
        segments = []
        for text in texts:
            said = speak(text, rng.choice(VOICES), rng.randint(130, 190), rng.randint(30, 70))
            start = len(audio) * 1000 // RATE
            audio += said
            segments.append({"startMs": start, "endMs": len(audio) * 1000 // RATE})
            audio += quiet(rng, rng.uniform(0.8, 1.3))
        save(name, kind, "SPAM", audio, segments)

    for i in range(4):
        spam(f"wake{i}", "WAKE", ["computer"] * 30)
    spam("normal0", "NORMAL", ["commuter", "compute", "computing", "come here", "complete", "camera"] * 4)

    for i in range(6):
        audio = quiet(rng, 0.5)
        while len(audio) < 60 * RATE:
            text = rng.choice(SENTENCES)
            audio += speak(text, rng.choice(VOICES), rng.randint(140, 190), rng.randint(30, 70))
            audio += quiet(rng, rng.uniform(0.3, 1.0))
        save(f"speech{i}", "SPEECH", "LONG", audio, [])

    for i, level in enumerate([60, 500, 2000]):
        save(f"noise{i}", "BACKGROUND", "LONG", quiet(rng, 40, level), [])

    (out / "manifest.json").write_text(json.dumps({"version": 1, "recordings": recordings}, indent=1))
    print(f"{len(recordings)} recordings in {out}")


if __name__ == "__main__":
    main()
