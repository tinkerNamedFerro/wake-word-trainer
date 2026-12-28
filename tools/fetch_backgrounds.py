#!/usr/bin/env python3
"""Fetch openly licensed background audio and build the app's default pack.

    python3 tools/fetch_backgrounds.py

Downloads (about 1.2 GB, kept in --cache):
  DEMAND, 16 kHz noise recordings of real rooms, streets and vehicles
      https://zenodo.org/records/1227121   CC BY-SA 3.0
      J. Thiemann, N. Ito, E. Vincent
  LibriSpeech dev-clean, read English speech from 40 speakers
      https://www.openslr.org/12/          CC BY 4.0
      V. Panayotov, G. Chen, D. Povey, S. Khudanpur

Writes app/src/main/assets/background/ (ignored by git): 8-bit mu-law mono 16 kHz
clips, noise_*.ulaw and speech_*.ulaw, plus LICENSES.txt. Build the APK after
running this to ship the pack. The full downloads stay in --cache and can be
given to `wwt train --negatives` for heavier training on a computer.

Needs ffmpeg on PATH.
"""

import argparse
import http.client
import shutil
import subprocess
import tarfile
import time
import urllib.request
import zipfile
from pathlib import Path

DEMAND = ["DKITCHEN", "DLIVING", "DWASHING", "OOFFICE", "PCAFETER", "TCAR", "STRAFFIC", "TBUS"]
DEMAND_URL = "https://zenodo.org/records/1227121/files/{}_16k.zip"
LIBRI_URL = "https://www.openslr.org/resources/12/dev-clean.tar.gz"

NOISE_SECONDS = 90  # per room
SPEECH_SECONDS = 45  # per speaker
SPEAKERS = 40

LICENSES = """Background audio bundled with Wake Word Trainer.

noise_*.ulaw: excerpts of DEMAND (https://zenodo.org/records/1227121),
(c) J. Thiemann, N. Ito, E. Vincent. CC BY-SA 3.0
https://creativecommons.org/licenses/by-sa/3.0/
Changes: one microphone channel, {noise} seconds per environment, mu-law encoded.

speech_*.ulaw: excerpts of LibriSpeech dev-clean (https://www.openslr.org/12/),
V. Panayotov, G. Chen, D. Povey, S. Khudanpur. CC BY 4.0
https://creativecommons.org/licenses/by/4.0/
Changes: {speech} seconds per speaker joined together, mu-law encoded.
"""


def fetch(url: str, to: Path, attempts: int = 20) -> None:
    """Download with resume: these are large files and the connection does drop."""
    if to.exists():
        return
    print(f"downloading {url}", flush=True)
    part = to.with_suffix(to.suffix + ".part")
    for attempt in range(1, attempts + 1):
        have = part.stat().st_size if part.exists() else 0
        headers = {"User-Agent": "wake-word-trainer"}
        if have:
            headers["Range"] = f"bytes={have}-"
        try:
            request = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(request, timeout=120) as response:
                resumed = response.status == 206
                total = response.headers.get("Content-Range", "").rpartition("/")[2]
                length = response.headers.get("Content-Length")
                expected = int(total) if total.isdigit() else int(length) if length else None
                with open(part, "ab" if resumed else "wb") as out:
                    shutil.copyfileobj(response, out, 1 << 20)
            if expected is not None and part.stat().st_size < expected:
                raise OSError(f"got {part.stat().st_size} of {expected} bytes")
            part.rename(to)
            return
        except (OSError, http.client.HTTPException) as error:
            if attempt == attempts:
                raise
            print(f"  interrupted ({type(error).__name__}), resuming", flush=True)
            time.sleep(min(30, 2 * attempt))


def encode(args: list, out: Path) -> None:
    # written aside first, so an interrupted run never leaves a short file behind
    part = out.with_suffix(".part")
    subprocess.run(
        ["ffmpeg", "-nostdin", "-v", "error", "-y", *args, "-ac", "1", "-ar", "16000", "-f", "mulaw", str(part)],
        check=True,
    )
    part.rename(out)


def main():
    root = Path(__file__).resolve().parent.parent
    ap = argparse.ArgumentParser()
    ap.add_argument("--cache", type=Path, default=Path.home() / ".cache" / "wake-word-trainer")
    ap.add_argument("--out", type=Path, default=root / "app" / "src" / "main" / "assets" / "background")
    args = ap.parse_args()
    downloads = args.cache / "downloads"
    audio = args.cache / "audio"
    downloads.mkdir(parents=True, exist_ok=True)
    audio.mkdir(parents=True, exist_ok=True)
    args.out.mkdir(parents=True, exist_ok=True)

    for name in DEMAND:
        archive = downloads / f"{name}_16k.zip"
        fetch(DEMAND_URL.format(name), archive)
        wav = audio / "demand" / f"{name}.wav"
        if not wav.exists():
            wav.parent.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(archive) as z:
                member = next(m for m in z.namelist() if m.endswith("ch01.wav"))
                part = wav.with_suffix(".part")
                with z.open(member) as src, open(part, "wb") as dst:
                    shutil.copyfileobj(src, dst)
                part.rename(wav)
        encode(["-ss", "30", "-t", str(NOISE_SECONDS), "-i", str(wav)], args.out / f"noise_{name.lower()}.ulaw")

    archive = downloads / "dev-clean.tar.gz"
    fetch(LIBRI_URL, archive)
    libri = audio / "librispeech"
    unpacked = libri / ".complete"
    if not unpacked.exists():
        libri.mkdir(parents=True, exist_ok=True)
        with tarfile.open(archive) as t:
            t.extractall(libri, filter="data")
        unpacked.touch()
    speakers = sorted((libri / "LibriSpeech" / "dev-clean").iterdir())[:SPEAKERS]
    for i, speaker in enumerate(speakers):
        files = sorted(speaker.rglob("*.flac"))
        listing = args.cache / "concat.txt"
        listing.write_text("".join(f"file '{f}'\n" for f in files[:12]))
        encode(
            ["-f", "concat", "-safe", "0", "-i", str(listing), "-t", str(SPEECH_SECONDS)],
            args.out / f"speech_{i:02d}.ulaw",
        )

    (args.out / "LICENSES.txt").write_text(LICENSES.format(noise=NOISE_SECONDS, speech=SPEECH_SECONDS))
    total = sum(f.stat().st_size for f in args.out.glob("*.ulaw"))
    print(f"{args.out}: {total / 1e6:.1f} MB, {total / 16000 / 60:.0f} minutes")


if __name__ == "__main__":
    main()
