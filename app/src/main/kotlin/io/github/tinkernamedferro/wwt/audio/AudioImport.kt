package io.github.tinkernamedferro.wwt.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import java.nio.ByteOrder
import wwt.audio.Resampler

/** Decodes any audio file the phone can play into 16 kHz mono. */
object AudioImport {
    private const val MAX_MINUTES = 30

    fun name(context: Context, uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment ?: "audio"

    fun decode(context: Context, uri: Uri): ShortArray {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("there is no audio in this file")
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = format.integer(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)

            var data = FloatArray(1 shl 16)
            var size = 0
            fun add(v: Float) {
                if (size == data.size) {
                    check(size < rate * 60 * MAX_MINUTES) { "longer than $MAX_MINUTES minutes; split it first" }
                    data = data.copyOf(size * 2)
                }
                data[size++] = v
            }

            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var fed = false
                var idle = 0
                while (true) {
                    if (!fed) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                fed = true
                            } else {
                                codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 10_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val out = codec.outputFormat
                        rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        encoding = out.integer(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    } else if (o >= 0) {
                        idle = 0
                        val buffer = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        // mix every channel down to one, in 16-bit units
                        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
                            val f = buffer.asFloatBuffer()
                            while (f.remaining() >= channels) {
                                var sum = 0f
                                repeat(channels) { sum += f.get() }
                                add(sum / channels * 32767f)
                            }
                        } else {
                            val s = buffer.asShortBuffer()
                            while (s.remaining() >= channels) {
                                var sum = 0f
                                repeat(channels) { sum += s.get() }
                                add(sum / channels)
                            }
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    } else {
                        check(!fed || ++idle < 500) { "the decoder stopped responding" }
                    }
                }
            } finally {
                codec.release()
            }
            check(size > 0) { "no audio could be decoded" }
            return Resampler.to16k(data.copyOf(size), rate)
        } finally {
            extractor.release()
        }
    }

    private fun MediaFormat.integer(key: String, or: Int) = if (containsKey(key)) getInteger(key) else or
}
