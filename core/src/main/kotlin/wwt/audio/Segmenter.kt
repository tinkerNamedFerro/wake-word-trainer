package wwt.audio

import kotlin.math.log10
import kotlin.math.max
import wwt.data.Segment

/**
 * Finds the utterances in a recording by loudness against the recording's own
 * noise floor, so it works both near the phone and across the room. It only
 * marks boundaries: the audio is never cut.
 */
object Segmenter {
    private const val FRAME = 160 // 10 ms
    private const val FRAME_MS = 10

    /** Frame levels in dBFS, with rumble below ~100 Hz removed first. */
    fun levels(samples: ShortArray): FloatArray {
        val out = FloatArray(samples.size / FRAME)
        var prevIn = 0f
        var prevOut = 0f
        var i = 0
        for (f in out.indices) {
            var sum = 0.0
            repeat(FRAME) {
                val x = samples[i++] / 32768f
                val y = 0.96f * (prevOut + x - prevIn)
                prevIn = x
                prevOut = y
                sum += y * y
            }
            out[f] = (10 * log10(sum / FRAME + 1e-12)).toFloat()
        }
        return out
    }

    /** Longest a single wake word is taken to last. */
    const val WORD_MAX_MS = 1200

    /** Anything shorter is a piece of a word, not the word. */
    const val WORD_MIN_MS = 350

    /**
     * Single words. Said quickly, or echoing across a room, several can stay
     * above the noise as one long stretch; those are split where they are
     * quietest. Far away, the quiet parts of one word can drop out and leave
     * pieces; those are joined again, and what is still too short is dropped.
     */
    fun words(samples: ShortArray): List<Segment> {
        // follow a word further into the quiet than for counting speech
        val found = segments(samples, minMs = 60, maxMs = WORD_MAX_MS, keepShare = 0.1f, keepDb = 4f, localNoise = true)
        return join(found).filter { it.endMs - it.startMs >= WORD_MIN_MS }
    }

    private fun join(found: List<Segment>, maxGapMs: Int = 250): List<Segment> {
        val out = found.toMutableList()
        fun joinable(i: Int) = i >= 0 && i + 1 < out.size &&
            out[i + 1].startMs - out[i].endMs <= maxGapMs && out[i + 1].endMs - out[i].startMs <= WORD_MAX_MS
        var i = 0
        while (i < out.size) {
            val short = out[i].endMs - out[i].startMs < WORD_MIN_MS
            val neighbours = listOf(i - 1, i).filter { short && joinable(it) }
            val first = neighbours.minByOrNull { out[it + 1].startMs - out[it].endMs }
            if (first == null) {
                i++
            } else {
                out[first] = Segment(out[first].startMs, out[first + 1].endMs)
                out.removeAt(first + 1)
                i = first
            }
        }
        return out
    }

    fun segments(
        samples: ShortArray,
        minMs: Int = 200,
        maxGapMs: Int = 200,
        maxMs: Int = Int.MAX_VALUE,
        keepShare: Float = 0.2f,
        keepDb: Float = 5f,
        localNoise: Boolean = false,
    ): List<Segment> {
        val db = levels(samples)
        if (db.isEmpty()) return emptyList()
        val sorted = db.copyOf().also { it.sort() }
        val floor = sorted[sorted.size / 10]
        val peak = sorted[(sorted.size * 98 / 100).coerceAtMost(sorted.size - 1)]
        if (peak - floor < 8f) return emptyList() // nothing stands out

        // loud enough to start a segment, and the quieter level that keeps it going
        val open = FloatArray(db.size) { max(floor + 9f, floor + (peak - floor) * 0.35f) }
        val keep = FloatArray(db.size) { max(floor + keepDb, floor + (peak - floor) * keepShare) }
        if (localNoise) raiseToLocalNoise(db, open, keep)

        val runs = ArrayList<IntRange>()
        var i = 0
        while (i < db.size) {
            if (db[i] < open[i]) {
                i++
                continue
            }
            var from = i
            while (from > 0 && db[from - 1] >= keep[from - 1]) from--
            var to = i
            while (to + 1 < db.size && db[to + 1] >= keep[to + 1]) to++
            val last = runs.lastOrNull()
            if (last != null && from - last.last - 1 <= maxGapMs / FRAME_MS) {
                runs[runs.size - 1] = last.first..to
            } else {
                runs.add(from..to)
            }
            i = to + 1
        }
        val parts = ArrayList<IntRange>()
        fun split(run: IntRange) {
            // leave at least 0.4 s on each side of a cut
            val from = run.first + 40
            val to = run.last - 40
            if ((run.last - run.first + 1) * FRAME_MS <= maxMs || from >= to) {
                parts.add(run)
                return
            }
            var quietest = from
            var lowest = Float.MAX_VALUE
            for (at in from..to) {
                var sum = 0f
                for (k in -3..3) sum += db[at + k]
                if (sum < lowest) {
                    lowest = sum
                    quietest = at
                }
            }
            split(run.first until quietest)
            split(quietest + 1..run.last)
        }
        runs.forEach(::split)
        return parts
            .filter { (it.last - it.first + 1) * FRAME_MS >= minMs }
            .map { Segment(it.first * FRAME_MS, (it.last + 1) * FRAME_MS) }
    }

    /**
     * A recording can be noisier in one part than in another. Judged by its quietest part,
     * all the noise in the rest would count as speech and run the words together.
     */
    private fun raiseToLocalNoise(db: FloatArray, open: FloatArray, keep: FloatArray) {
        val step = 50 // 0.5 s
        val reach = 500 // 5 s either way
        for (from in db.indices step step) {
            val near = db.copyOfRange(max(0, from - reach), minOf(db.size, from + step + reach)).also { it.sort() }
            // with pauses between the words, a quarter of the time is surely noise
            val noise = near[near.size / 4]
            val loud = near[near.size * 98 / 100]
            for (i in from until minOf(db.size, from + step)) {
                open[i] = max(open[i], noise + max(10f, (loud - noise) * 0.45f))
                keep[i] = max(keep[i], noise + max(6f, (loud - noise) * 0.25f))
            }
        }
    }

    /** Peak level in dBFS. */
    fun peakDb(samples: ShortArray, from: Int = 0, to: Int = samples.size): Float {
        var peak = 0
        for (i in from until to) peak = max(peak, kotlin.math.abs(samples[i].toInt()))
        return (20 * log10(peak / 32768.0 + 1e-9)).toFloat()
    }
}
