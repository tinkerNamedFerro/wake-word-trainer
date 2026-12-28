package wwt.audio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/** Brings imported audio to the 16 kHz everything here works in (windowed-sinc filter). */
object Resampler {
    /** [input] is mono in 16-bit units at [rate] Hz. */
    fun to16k(input: FloatArray, rate: Int): ShortArray {
        require(rate in 4000..384_000) { "unsupported sample rate $rate" }
        fun clip(v: Float) = Math.round(v).coerceIn(-32768, 32767).toShort()
        if (rate == SAMPLE_RATE) return ShortArray(input.size) { clip(input[it]) }

        // cut just below the lower of the two Nyquist limits
        val cutoff = 0.45 * minOf(rate, SAMPLE_RATE) / rate
        val half = ceil(8 / cutoff).toInt()
        val phases = HashMap<Int, FloatArray>()
        val out = ShortArray((input.size.toLong() * SAMPLE_RATE / rate).toInt())
        for (i in out.indices) {
            val position = i.toLong() * rate
            val base = (position / SAMPLE_RATE).toInt()
            val phase = (position % SAMPLE_RATE).toInt()
            val kernel = phases.getOrPut(phase) {
                val frac = phase.toDouble() / SAMPLE_RATE
                val k = FloatArray(2 * half) { j ->
                    val x = j - half + 1 - frac
                    val s = if (x == 0.0) 2 * cutoff else sin(2 * PI * cutoff * x) / (PI * x)
                    val window = 0.54 + 0.46 * cos(PI * x / half)
                    (s * window).toFloat()
                }
                val sum = k.sum()
                for (j in k.indices) k[j] /= sum
                k
            }
            var acc = 0f
            for (j in kernel.indices) {
                val at = base + j - half + 1
                if (at >= 0 && at < input.size) acc += input[at] * kernel[j]
            }
            out[i] = clip(acc)
        }
        return out
    }
}
