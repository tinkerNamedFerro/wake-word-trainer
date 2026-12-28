# Wake Word Trainer

An Android app for making your own wake word: record samples on the phone's own microphone,
train a small model on the phone, test it, and export it for the phone's low-power DSP.
The default word is **computer**, said as a command; any word can be trained.

**Status: experimental.** Recording, training, testing and export work. Loading a model onto a
DSP is done by a separate app and is not yet verified on real Pixel 11 hardware.

## Using it

1. **Record.** *Repeat the word* (timed, keep saying it), *One at a time* (single clips),
   *Read aloud* (sentences on screen, so you don't have to make them up) and *Background*.
   Mix distances. Aim for 300 command utterances, 100 casual ones and plenty of other audio.
   Audio files and earlier exports can be imported on the *Data* tab.
2. **Train** on the *Train* tab. It reports, on audio it did not learn from, how many commands it
   heard, how often it fired on the casual word, and false accepts per hour.
3. **Test** live: say it when asked, or leave the TV on and count false alarms. Triggers are saved;
   mark them *That was me* or *Not me* and train again.
4. **Export** to the phone's Download folder.

### Running a model on the DSP

Android 13 or newer on a Google Pixel, with [Shizuku](https://shizuku.rikka.app/) and
[LibreWakeWord](https://github.com/w1b/LibreWakeWord). In LibreWakeWord's settings choose
*Add microWakeWord model*, pick both exported files (press and hold the first, tap the second),
then arm it.
To choose what a detection opens, pick *Duet / app chosen in Wake Word Trainer* under
LibreWakeWord's *Open an app* and set the app on the trainer's Setup tab.
Nothing is flashed; a reboot returns the phone to stock. LibreWakeWord's author ran custom
models on a Pixel 8a; other devices are unverified.

## Build

JDK 17 and the Android SDK (platform 35).

    python3 tools/fetch_backgrounds.py      # optional: background noise and voices, about 1.2 GB, needs ffmpeg
    ./gradlew :core:test :app:assembleDebug
    adb install -r app/build/outputs/apk/debug/app-debug.apk

Always update with `install -r`. Uninstalling the app deletes its recordings.

## Training on a computer

The same trainer runs on a PC, with more steps and any audio you like as extra "not the word":

    ./gradlew :cli:installDist
    cli/build/install/wwt/bin/wwt train --data export.zip --out run1 --negatives ~/audiobooks

## How it works

`core` is plain Kotlin, shared by the app and the command line tool. It computes the same audio
features as the DSP path (bit for bit), trains microWakeWord's MixedNet, and writes the weights
into a TFLite converter-made int8 template (`tools/build_template.py`), so the phone produces a
normal `.tflite` without TensorFlow. `tools/verify_export.py` checks an exported model against the
trainer.

## Your recordings

They stay on the phone unless you export them. The app has no network permission. Recordings and
models are personal data: they are ignored by git and should never be committed.

## Licence

Apache License 2.0, see `LICENSE`. Credits and third-party licences: `THIRD_PARTY_NOTICES.md`.
