package wwt

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import wwt.audio.Resampler
import wwt.data.LineAdvance
import wwt.data.Script

class ImportTest {
    private fun tone(hz: Double, rate: Int) = FloatArray(rate) { (10_000 * sin(2 * PI * hz * it / rate)).toFloat() }

    private fun rms(x: ShortArray) = sqrt(x.drop(500).dropLast(500).sumOf { it.toDouble() * it } / (x.size - 1000))

    @Test
    fun resamplesSpeechBandAndRemovesWhatWouldAlias() {
        for (rate in listOf(8000, 22_050, 44_100, 48_000)) {
            val out = Resampler.to16k(tone(1000.0, rate), rate)
            assertEquals(16_000, out.size)
            assertEquals("$rate", 7071.0, rms(out), 150.0)
            // the same tone, not merely the same loudness
            val wrong = (500 until 15_500).maxOf { abs(out[it] - 10_000 * sin(2 * PI * 1000 * it / 16_000.0)) }
            assertTrue("$rate: $wrong", wrong < 300)
        }
        // 12 kHz cannot exist at 16 kHz and must not fold back as 4 kHz
        assertTrue(rms(Resampler.to16k(tone(12_000.0, 48_000), 48_000)) < 100)
    }

    @Test
    fun sentencesUseTheWordAndReadingNeverDoes() {
        assertTrue(Script.sentences("computer").size >= 50)
        for (word in listOf("computer", "Jarvis", "hey house")) {
            assertTrue(word, Script.sentences(word).all { it.contains(word, ignoreCase = true) })
            assertTrue(word, Script.reading(word).none { it.contains(Regex("\\b$word\\b", RegexOption.IGNORE_CASE)) })
            assertTrue(Script.reading(word).size >= 25)
        }
        // near-sounding words are read as ordinary speech
        assertTrue(Script.reading("computer").any { "commuter" in it })
    }

    @Test
    fun advancesAfterALineAndAPause() {
        val advance = LineAdvance()
        fun feed(n: Int, db: Float) = (1..n).count { advance.push(db) }
        assertEquals(0, feed(10, -65f))
        assertEquals(0, feed(15, -30f))
        assertEquals(0, feed(3, -65f)) // a comma
        assertEquals(0, feed(10, -30f))
        assertEquals(1, feed(20, -65f))
        // a cough is not a line
        assertEquals(0, feed(2, -20f) + feed(20, -65f))
    }
}
