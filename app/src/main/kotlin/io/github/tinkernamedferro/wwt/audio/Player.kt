package io.github.tinkernamedferro.wwt.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.File
import kotlin.concurrent.thread
import wwt.audio.SAMPLE_RATE
import wwt.audio.Wav

/** Plays a stretch of a recording, boosted so that quiet far-field clips are audible. */
object Player {
    private var track: AudioTrack? = null

    fun play(file: File, fromMs: Int = 0, toMs: Int = Int.MAX_VALUE) {
        thread {
            val all = runCatching { Wav.read(file) }.getOrNull() ?: return@thread
            val perMs = SAMPLE_RATE / 1000
            val from = (fromMs.toLong() * perMs).coerceIn(0, all.size.toLong()).toInt()
            val to = (toMs.toLong() * perMs).coerceIn(from.toLong(), all.size.toLong()).toInt()
            if (to - from < 2) return@thread
            val part = all.copyOfRange(from, to)
            val peak = part.maxOf { kotlin.math.abs(it.toInt()) }.coerceAtLeast(1)
            val gain = (20000f / peak).coerceIn(1f, 30f)
            for (i in part.indices) part[i] = (part[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
            start(part)
        }
    }

    @Synchronized
    private fun start(samples: ShortArray) {
        track?.release()
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 2)
            .build()
        t.write(samples, 0, samples.size)
        t.play()
        track = t
    }
}
