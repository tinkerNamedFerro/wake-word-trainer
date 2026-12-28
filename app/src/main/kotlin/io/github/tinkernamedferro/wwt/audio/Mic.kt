package io.github.tinkernamedferro.wwt.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import io.github.tinkernamedferro.wwt.Source
import wwt.audio.SAMPLE_RATE

/**
 * The phone's own microphone as close to raw as an app can get it: 16 kHz mono,
 * no gain control, noise suppression or echo cancelling, and never a headset.
 */
class Mic(context: Context, source: Source) : AutoCloseable {
    private val record: AudioRecord

    @Volatile
    private var closed = false

    init {
        record = open(source)
        val builtIn = context.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        if (builtIn != null) record.preferredDevice = builtIn
        val session = record.audioSessionId
        if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session)?.enabled = false
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session)?.enabled = false
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session)?.enabled = false
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "the microphone is busy" }
    }

    @SuppressLint("MissingPermission") // callers check RECORD_AUDIO first
    private fun open(source: Source): AudioRecord {
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord(
            source.id,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(min, SAMPLE_RATE * 2), // one second, so a busy CPU loses nothing
        )
        check(r.state == AudioRecord.STATE_INITIALIZED) { "cannot open the ${source.title} source" }
        return r
    }

    /** Blocks until [buf] is full; returns the number of samples read. */
    fun read(buf: ShortArray): Int {
        val n = record.read(buf, 0, buf.size)
        check(n >= 0) { "microphone read failed ($n)" }
        return n
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { record.stop() }
        record.release()
    }
}
