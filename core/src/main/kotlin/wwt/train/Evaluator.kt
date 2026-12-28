package wwt.train

import kotlinx.serialization.Serializable
import wwt.audio.SAMPLE_RATE
import wwt.detect.Smoother
import wwt.detect.events
import wwt.frontend.MicroFrontend
import wwt.model.Parallel
import wwt.model.Spec

private const val MS = SAMPLE_RATE / 1000
private const val STEP_SAMPLES = Spec.STRIDE * MicroFrontend.STEP

/** Anything that maps a whole recording to one probability per 30 ms. */
fun interface Scorer {
    /** Probabilities for windows ending at frames `WINDOW_FRAMES - 1 + 3k`. */
    fun scores(features: Features): FloatArray
}

@Serializable
data class Operating(
    val cutoff: Float,
    /** Share of held-out command utterances that fired. */
    val recall: Float,
    /** Share of held-out casual "word" utterances that fired. */
    val casualRate: Float,
    val falsePerHour: Float,
)

@Serializable
data class Report(
    val chosen: Operating,
    val curve: List<Operating>,
    val heldCommands: Int,
    val heldCasual: Int,
    val heldNegativeMinutes: Float,
)

/** Judges a model on audio it did not learn from. */
object Evaluator {
    fun smooth(scores: FloatArray, window: Int = 5): FloatArray {
        val s = Smoother(window)
        return FloatArray(scores.size) { s.push(scores[it]) }
    }

    /** Highest smoothed score while or just after the utterance is said. */
    fun peak(u: Utterance, scorer: Scorer): Float {
        // three seconds of lead-in fills the window before the word starts
        val from = u.segment.startMs * MS - 3 * SAMPLE_RATE
        val to = u.segment.endMs * MS + SAMPLE_RATE * 12 / 10
        val audio = ShortArray(to - from) {
            val i = from + it
            // outside the recording repeat its start or end, which are room sound
            u.audio[i.mod(u.audio.size)]
        }
        val smoothed = smooth(scorer.scores(Features.of(audio)))
        val first = (Spec.WINDOW_FRAMES - 1) * MicroFrontend.STEP + MicroFrontend.WINDOW
        var best = 0f
        for (k in smoothed.indices) {
            val endMs = (from + first + k * STEP_SAMPLES) / MS
            if (endMs >= u.segment.startMs + 200 && endMs <= u.segment.endMs + 900) best = maxOf(best, smoothed[k])
        }
        return best
    }

    /**
     * @param targetFalsePerHour the chosen cutoff is the one that hears the most
     *   commands without firing more often than this on other audio
     */
    fun run(
        split: Split,
        scorer: Scorer,
        parallel: Parallel,
        targetFalsePerHour: Float = 0.5f,
    ): Report {
        val commands = FloatArray(split.heldPositives.size)
        parallel.forEach(commands.size) { i, _ -> commands[i] = peak(split.heldPositives[i], scorer) }
        val casual = FloatArray(split.heldHardNegatives.size)
        parallel.forEach(casual.size) { i, _ -> casual[i] = peak(split.heldHardNegatives[i], scorer) }
        val series = arrayOfNulls<FloatArray>(split.heldStretches.size)
        parallel.forEach(series.size) { i, _ ->
            series[i] = smooth(scorer.scores(Features.of(split.heldStretches[i].audio)))
        }
        val hours = split.heldStretches.sumOf { it.audio.size.toLong() } / (SAMPLE_RATE * 3600.0)

        val curve = (10..99).map { percent ->
            val cutoff = percent / 100f
            Operating(
                cutoff = cutoff,
                recall = share(commands, cutoff),
                casualRate = share(casual, cutoff),
                falsePerHour = if (hours > 0) (series.sumOf { events(it!!, cutoff) } / hours).toFloat() else 0f,
            )
        }
        return Report(
            chosen = choose(curve, targetFalsePerHour),
            curve = curve,
            heldCommands = commands.size,
            heldCasual = casual.size,
            heldNegativeMinutes = (hours * 60).toFloat(),
        )
    }

    private fun share(peaks: FloatArray, cutoff: Float) =
        if (peaks.isEmpty()) 0f else peaks.count { it >= cutoff } / peaks.size.toFloat()

    fun choose(curve: List<Operating>, targetFalsePerHour: Float): Operating {
        // missing a command and firing on casual speech both count against a cutoff
        fun value(o: Operating) = o.recall - 0.5f * o.casualRate
        val allowed = curve.filter { it.falsePerHour <= targetFalsePerHour }
            .ifEmpty {
                val least = curve.minOf { it.falsePerHour }
                curve.filter { it.falsePerHour == least }
            }
        val best = allowed.maxOf { value(it) }
        val good = allowed.filter { value(it) >= best - 1e-6f }
        // the middle of the equally good range is the safest against drift
        return good[good.size / 2]
    }
}
