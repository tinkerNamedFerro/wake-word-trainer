package wwt.detect

/** How the DSP decides: the mean of the last [window] probabilities against a cutoff. */
class Smoother(private val window: Int = 5) {
    private val last = FloatArray(window)
    private var n = 0

    fun push(p: Float): Float {
        last[n % window] = p
        n++
        var sum = 0f
        for (i in 0 until minOf(n, window)) sum += last[i]
        return sum / window
    }

    fun reset() {
        last.fill(0f)
        n = 0
    }
}

sealed interface Heard {
    val score: Float

    /** The score crossed the cutoff. */
    data class Detected(override val score: Float) : Heard

    /** The score rose close to the cutoff and fell away again. */
    data class NearMiss(override val score: Float) : Heard
}

/**
 * Turns a stream of probabilities (one per 30 ms) into detections and near
 * misses. After either, it stays quiet for [refractorySteps].
 */
class Detector(
    private val cutoff: Float,
    private val nearCutoff: Float = cutoff / 2,
    // one second: long enough for one word, short enough to hear the next
    private val refractorySteps: Int = 33,
    smoothing: Int = 5,
) {
    private val smoother = Smoother(smoothing)
    private var quiet = 0
    private var peak = 0f

    /** The smoothed score of the last [push]. */
    var score = 0f
        private set

    fun push(p: Float): Heard? {
        score = smoother.push(p)
        if (quiet > 0) {
            quiet--
            // one utterance gives one event: wait for the score to drop before listening again
            if (quiet == 0 && score >= nearCutoff) quiet = 1
            return null
        }
        if (score >= cutoff) {
            quiet = refractorySteps
            peak = 0f
            return Heard.Detected(score)
        }
        if (score >= nearCutoff) {
            peak = maxOf(peak, score)
        } else if (peak > 0f) {
            val best = peak
            peak = 0f
            quiet = refractorySteps
            return Heard.NearMiss(best)
        }
        return null
    }

    fun reset() {
        smoother.reset()
        quiet = 0
        peak = 0f
        score = 0f
    }

    companion object {
        /** Seconds within which a second attempt marks the near miss before it as probably real. */
        const val REPEAT_WINDOW_MS = 6_000L

        fun isRepeat(nearMissAt: Long, now: Long): Boolean = now - nearMissAt in 0..REPEAT_WINDOW_MS
    }
}

/** Number of separate times a smoothed series reaches [cutoff]. */
fun events(smoothed: FloatArray, cutoff: Float, refractorySteps: Int = 66): Int {
    var count = 0
    var i = 0
    while (i < smoothed.size) {
        if (smoothed[i] >= cutoff) {
            count++
            i += refractorySteps
        } else {
            i++
        }
    }
    return count
}
