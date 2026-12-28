package io.github.tinkernamedferro.wwt.listen

import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import wwt.audio.SAMPLE_RATE
import wwt.audio.Segmenter
import wwt.audio.Wav
import wwt.data.Dataset
import wwt.data.Kind
import wwt.data.Mode
import wwt.data.Recording
import wwt.data.Trigger

/** The last few seconds of microphone audio. */
class Ring(seconds: Int = 4) {
    private val data = ShortArray(SAMPLE_RATE * seconds)
    private var written = 0L

    fun write(samples: ShortArray, count: Int) {
        for (i in 0 until count) data[((written + i) % data.size).toInt()] = samples[i]
        written += count
    }

    fun snapshot(): ShortArray {
        val n = minOf(written, data.size.toLong()).toInt()
        val from = written - n
        return ShortArray(n) { data[((from + it) % data.size).toInt()] }
    }
}

/** Every trigger is kept, to learn from later. */
object Clips {
    fun save(
        dataset: Dataset,
        audio: ShortArray,
        trigger: Trigger,
        kind: Kind,
        reviewed: Boolean,
        score: Float,
        source: String,
    ): Recording {
        val now = System.currentTimeMillis()
        val id = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date(now)) +
            "-" + trigger.name.lowercase()
        Wav.write(dataset.audioFile(id), audio)
        val recording = Recording(
            id = id,
            kind = kind,
            mode = Mode.TRIGGER,
            source = source,
            durationMs = audio.size / (SAMPLE_RATE / 1000),
            createdAt = now,
            // the word is the last thing said before the trigger
            segments = listOfNotNull(Segmenter.segments(audio).lastOrNull()),
            trigger = trigger,
            reviewed = reviewed,
            score = score,
            device = "${Build.MANUFACTURER} ${Build.MODEL}",
        )
        dataset.add(recording)
        return recording
    }
}
