package wwt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import wwt.detect.Detector
import wwt.detect.Heard
import wwt.detect.events
import wwt.train.Evaluator
import wwt.train.Operating

class DetectorTest {
    private fun run(detector: Detector, vararg parts: Pair<Int, Float>) =
        parts.flatMap { (n, p) -> List(n) { p } }.mapNotNull { detector.push(it) }

    @Test
    fun oneUtteranceFiresOnce() {
        val heard = run(Detector(0.8f), 20 to 0f, 200 to 1f, 80 to 0f)
        assertEquals(1, heard.size)
        assertTrue(heard[0] is Heard.Detected)
    }

    @Test
    fun separateUtterancesEachFire() {
        val heard = run(Detector(0.8f), 10 to 1f, 80 to 0f, 10 to 1f, 80 to 0f)
        assertEquals(2, heard.size)
    }

    @Test
    fun commandsSaidBackToBackAllCount() {
        // half a second of word, a second of quiet, ten times
        val parts = Array(10) { listOf(17 to 1f, 33 to 0f) }.flatMap { it }.toTypedArray()
        assertEquals(10, run(Detector(0.8f), *parts).size)
    }

    @Test
    fun aScoreThatOnlyComesCloseIsANearMiss() {
        val heard = run(Detector(0.8f), 20 to 0f, 10 to 0.6f, 40 to 0f)
        assertEquals(listOf(Heard.NearMiss(0.6f)), heard.map { Heard.NearMiss(Math.round(it.score * 10) / 10f) })
        assertTrue(heard[0] is Heard.NearMiss)
    }

    @Test
    fun aDetectionIsNotAlsoANearMiss() {
        val heard = run(Detector(0.8f), 10 to 0.6f, 10 to 1f, 100 to 0f)
        assertEquals(1, heard.size)
        assertTrue(heard[0] is Heard.Detected)
    }

    @Test
    fun repeatWindow() {
        assertTrue(Detector.isRepeat(1000, 4000))
        assertTrue(!Detector.isRepeat(1000, 20_000))
    }

    @Test
    fun countsEvents() {
        val series = FloatArray(400)
        series.fill(0.9f, 10, 20)
        series.fill(0.9f, 200, 220)
        assertEquals(2, events(series, 0.5f))
        assertEquals(0, events(series, 0.95f))
    }

    @Test
    fun cutoffRespectsTheFalseAcceptTarget() {
        val curve = listOf(
            Operating(0.3f, recall = 1f, casualRate = 0.5f, falsePerHour = 6f),
            Operating(0.6f, recall = 0.9f, casualRate = 0.1f, falsePerHour = 0.4f),
            Operating(0.9f, recall = 0.5f, casualRate = 0f, falsePerHour = 0f),
        )
        assertEquals(0.6f, Evaluator.choose(curve, 0.5f).cutoff)
        assertEquals(0.9f, Evaluator.choose(curve, 0.1f).cutoff)
        // nothing meets the target: the quietest one
        assertEquals(0.3f, Evaluator.choose(curve.take(1), 0.5f).cutoff)
    }
}
