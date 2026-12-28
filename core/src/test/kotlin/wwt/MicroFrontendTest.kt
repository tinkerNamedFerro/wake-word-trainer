package wwt

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import wwt.frontend.MicroFrontend

class MicroFrontendTest {
    private fun shorts(name: String): ShortArray {
        val bytes = javaClass.getResourceAsStream("/$name")!!.readBytes()
        val out = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    private val audio = shorts("golden_audio.raw")
    private val golden = shorts("golden_features.bin")

    private fun run(chunk: Int): List<IntArray> {
        val frontend = MicroFrontend()
        val out = ArrayList<IntArray>()
        var pos = 0
        while (pos < audio.size) {
            val n = minOf(chunk, audio.size - pos)
            frontend.process(audio, pos, n) { out.add(it.copyOf()) }
            pos += n
        }
        return out
    }

    @Test
    fun matchesTheReferenceImplementationBitForBit() {
        val frames = run(160)
        assertEquals(golden.size / MicroFrontend.CHANNELS, frames.size)
        frames.forEachIndexed { i, frame ->
            val want = IntArray(MicroFrontend.CHANNELS) { golden[i * MicroFrontend.CHANNELS + it].toInt() and 0xFFFF }
            assertArrayEquals("frame $i", want, frame)
        }
    }

    @Test
    fun chunkSizeDoesNotChangeTheResult() {
        val a = run(160)
        for (chunk in listOf(1, 77, 1000, audio.size)) {
            val b = run(chunk)
            assertEquals(a.size, b.size)
            a.indices.forEach { assertArrayEquals(a[it], b[it]) }
        }
    }
}
