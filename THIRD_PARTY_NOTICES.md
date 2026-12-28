# Third-party notices

## Code in this repository

**TensorFlow Lite Micro audio frontend** (`core/src/main/kotlin/wwt/frontend/MicroFrontend.kt`
is a Kotlin port of `tensorflow/lite/experimental/microfrontend`)
Copyright 2018-2019 The TensorFlow Authors. Apache License 2.0 (see `LICENSE`).
Modified: rewritten in Kotlin.

**KISS FFT** (its 16-bit fixed-point FFT, ported in the same file)
Copyright (c) 2003-2010, Mark Borgerding. All rights reserved. BSD 3-Clause:

> Redistribution and use in source and binary forms, with or without modification, are permitted
> provided that the following conditions are met:
>
> 1. Redistributions of source code must retain the above copyright notice, this list of
>    conditions and the following disclaimer.
> 2. Redistributions in binary form must reproduce the above copyright notice, this list of
>    conditions and the following disclaimer in the documentation and/or other materials provided
>    with the distribution.
> 3. Neither the name of the author nor the names of any contributors may be used to endorse or
>    promote products derived from this software without specific prior written permission.
>
> THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR
> IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
> FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR
> CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
> CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
> SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
> THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR
> OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
> POSSIBILITY OF SUCH DAMAGE.

**microWakeWord** (`app/src/main/assets/template.tflite` is the MixedNet architecture built by
its code, with random weights; `core` trains the same architecture)
https://github.com/OHF-Voice/micro-wake-word, by Kevin Ahrendt. Apache License 2.0.

**Gradle wrapper**: Apache License 2.0.

## Libraries in the built app

LiteRT, AndroidX, Jetpack Compose, Kotlin and kotlinx libraries: Apache License 2.0.
Shizuku API: MIT License, Copyright (c) 2021 RikkaW.

## Background audio (not in the repository)

`tools/fetch_backgrounds.py` downloads it and writes its attribution into the pack
(`app/src/main/assets/background/LICENSES.txt`). An APK built with the pack includes excerpts of
DEMAND (CC BY-SA 3.0) and LibriSpeech (CC BY 4.0) and must keep that file.

## Not included

[LibreWakeWord](https://github.com/w1b/LibreWakeWord) (AGPL-3.0) is a separate app that loads the
exported models. None of its code is in this repository.
