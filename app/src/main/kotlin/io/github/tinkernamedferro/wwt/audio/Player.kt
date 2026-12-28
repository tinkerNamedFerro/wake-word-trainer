package io.github.tinkernamedferro.wwt.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.File
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import wwt.audio.SAMPLE_RATE
import wwt.audio.Wav

data class Playback(val title: String, val positionMs: Int, val durationMs: Int, val playing: Boolean)

/** Plays a stretch of a recording, boosted so that quiet far-field clips are audible. */
object Player {
    private const val PER_MS = SAMPLE_RATE / 1000

    private var track: AudioTrack? = null
    private var frames = 0
    private var request = 0
    private val current = MutableStateFlow<Playback?>(null)

    /** What is loaded, for the controls; null when nothing is. */
    val playback: StateFlow<Playback?> = current

    fun play(file: File, title: String, fromMs: Int = 0, toMs: Int = Int.MAX_VALUE) {
        val mine = synchronized(this) { ++request }
        thread {
            val all = runCatching { Wav.read(file) }.getOrNull() ?: return@thread
            val from = (fromMs.toLong() * PER_MS).coerceIn(0, all.size.toLong()).toInt()
            val to = (toMs.toLong() * PER_MS).coerceIn(from.toLong(), all.size.toLong()).toInt()
            if (to - from < 2) return@thread
            val part = all.copyOfRange(from, to)
            val peak = part.maxOf { kotlin.math.abs(it.toInt()) }.coerceAtLeast(1)
            val gain = (20000f / peak).coerceIn(1f, 30f)
            for (i in part.indices) part[i] = (part[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
            start(part, title, mine)
        }
    }

    @Synchronized
    private fun start(samples: ShortArray, title: String, mine: Int) {
        if (mine != request) return // something else was asked for while this loaded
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
        frames = samples.size
        current.value = Playback(title, 0, frames / PER_MS, playing = true)
    }

    /** Reads the position; the controls call this while they are on screen. */
    @Synchronized
    fun tick() {
        val t = track ?: return
        val now = current.value ?: return
        if (!now.playing) return
        val at = t.playbackHeadPosition
        if (at >= frames) {
            t.pause()
            current.value = now.copy(positionMs = now.durationMs, playing = false)
        } else {
            current.value = now.copy(positionMs = at / PER_MS)
        }
    }

    @Synchronized
    fun toggle() {
        val t = track ?: return
        val now = current.value ?: return
        if (now.playing) {
            t.pause()
            current.value = now.copy(positionMs = t.playbackHeadPosition / PER_MS, playing = false)
        } else {
            // from the start again if it had finished
            if (now.positionMs >= now.durationMs) seek(0)
            track?.play()
            current.value = current.value?.copy(playing = true)
        }
    }

    @Synchronized
    fun seek(ms: Int) {
        val t = track ?: return
        val now = current.value ?: return
        val frame = (ms.toLong() * PER_MS).coerceIn(0, frames - 1L).toInt()
        t.pause()
        t.playbackHeadPosition = frame
        if (now.playing) t.play()
        current.value = now.copy(positionMs = frame / PER_MS)
    }

    @Synchronized
    fun stop() {
        request++
        track?.release()
        track = null
        current.value = null
    }
}
