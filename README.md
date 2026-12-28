# Wake Word Trainer

An Android app that records wake word training data on the phone's own microphone,
trains a small model, tests it, and hands it to a loader that runs it on the DSP.
The default word is **computer**, said as a command; any word can be trained.

Status: recording and export work. Training, testing and DSP hand-off are in progress.

## Build

    ./gradlew :core:test :app:assembleDebug
    adb install -r app/build/outputs/apk/debug/app-debug.apk

Always update with `install -r`. Uninstalling the app deletes its recordings.

Recordings and models are personal data and are never committed.

## Credits

The audio front-end is a port of the TensorFlow Lite Micro microfrontend (Apache 2.0)
with its fixed-point kissfft (BSD 3-clause, Mark Borgerding). The model is
microWakeWord's MixedNet (Apache 2.0, Kevin Ahrendt).
