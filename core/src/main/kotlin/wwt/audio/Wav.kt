package wwt.audio

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

const val SAMPLE_RATE = 16_000

/** 16 kHz mono 16-bit PCM WAV, the only audio format this project stores. */
object Wav {
    private const val HEADER = 44

    private fun header(dataBytes: Int): ByteArray {
        val b = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        b.putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(dataBytes)
        return b.array()
    }

    private fun toBytes(samples: ShortArray, count: Int): ByteArray {
        val b = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.asShortBuffer().put(samples, 0, count)
        return b.array()
    }

    fun write(file: File, samples: ShortArray) {
        file.parentFile?.mkdirs()
        file.outputStream().use {
            it.write(header(samples.size * 2))
            it.write(toBytes(samples, samples.size))
        }
    }

    /**
     * Streams a recording to disk. The header is rewritten on every [flush] so a
     * killed app still leaves a playable file.
     */
    class Writer(file: File) : AutoCloseable {
        private val out: RandomAccessFile
        var samples = 0
            private set

        init {
            file.parentFile?.mkdirs()
            out = RandomAccessFile(file, "rw")
            out.setLength(0)
            out.write(header(0))
        }

        fun write(buf: ShortArray, count: Int) {
            out.write(toBytes(buf, count))
            samples += count
        }

        fun flush() {
            val end = out.filePointer
            out.seek(0)
            out.write(header(samples * 2))
            out.seek(end)
        }

        override fun close() {
            flush()
            out.close()
        }
    }

    fun read(file: File): ShortArray = file.inputStream().use { read(it) }

    fun read(input: InputStream): ShortArray {
        val bytes = input.readBytes()
        require(bytes.size >= HEADER && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a WAV file" }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var formatOk = false
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val size = b.getInt(pos + 4)
            val body = pos + 8
            if (id == "fmt ") {
                val channels = b.getShort(body + 2).toInt()
                val rate = b.getInt(body + 4)
                val bits = b.getShort(body + 14).toInt()
                require(channels == 1 && rate == SAMPLE_RATE && bits == 16) {
                    "need 16 kHz mono 16-bit, got $rate Hz $channels ch $bits bit"
                }
                formatOk = true
            } else if (id == "data") {
                require(formatOk) { "data chunk before fmt chunk" }
                // a truncated or unfinished header: take what is there
                val len = if (size <= 0 || body + size > bytes.size) bytes.size - body else size
                val out = ShortArray(len / 2)
                ByteBuffer.wrap(bytes, body, out.size * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
                return out
            }
            pos = body + size + (size and 1)
        }
        error("no data chunk")
    }
}
