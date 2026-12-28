package wwt.frontend

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln1p
import kotlin.math.pow
import kotlin.math.sin

/*
 * Kotlin port of the TensorFlow Lite Micro audio frontend
 * (tensorflow/lite/experimental/microfrontend, Apache 2.0) with the settings
 * microWakeWord uses, including the 16-bit fixed-point kissfft (Mark
 * Borgerding, BSD 3-clause). It reproduces the C code bit for bit, so features
 * computed on the phone equal the ones the DSP and the PC compute.
 * MicroFrontendTest checks that against pymicro-features.
 */

/** 30 ms windows every 10 ms of 16 kHz audio, 40 PCAN log-mel channels. */
class MicroFrontend {
    private val input = ShortArray(WINDOW)
    private var inputUsed = 0
    private val windowed = ShortArray(WINDOW)
    private val fft = RealFft()
    private val spectrumRe = IntArray(FFT_SIZE / 2 + 1)
    private val spectrumIm = IntArray(FFT_SIZE / 2 + 1)
    private val energy = IntArray(FFT_SIZE / 2 + 1)
    private val work = LongArray(CHANNELS + 1)
    private val signal = IntArray(CHANNELS)
    private val estimate = IntArray(CHANNELS)

    fun reset() {
        input.fill(0)
        inputUsed = 0
        estimate.fill(0)
    }

    /**
     * Feeds samples and calls [sink] with each new frame of 40 raw features
     * (unsigned 16-bit values). The array is reused between calls.
     */
    fun process(samples: ShortArray, offset: Int = 0, count: Int = samples.size - offset, sink: (IntArray) -> Unit) {
        var pos = offset
        var left = count
        while (left > 0) {
            val n = minOf(left, WINDOW - inputUsed)
            samples.copyInto(input, inputUsed, pos, pos + n)
            inputUsed += n
            pos += n
            left -= n
            if (inputUsed == WINDOW) {
                sink(frame())
                input.copyInto(input, 0, STEP, WINDOW)
                inputUsed -= STEP
            }
        }
    }

    /** All frames of a clip as floats (the model's training scale), frontend state starting fresh. */
    fun features(samples: ShortArray): Array<FloatArray> {
        reset()
        val out = ArrayList<FloatArray>(samples.size / STEP + 1)
        process(samples) { f -> out.add(FloatArray(CHANNELS) { f[it] * FLOAT_SCALE }) }
        return out.toTypedArray()
    }

    private fun frame(): IntArray {
        var maxAbs = 0
        for (i in 0 until WINDOW) {
            val v = ((input[i] * COEFFICIENTS[i]) shr WINDOW_BITS).toShort()
            windowed[i] = v
            val a = (if (v < 0) -v else v.toInt()).toShort().toInt()
            if (a > maxAbs) maxAbs = a
        }
        val shift = 15 - msb32(maxAbs)
        fft.transform(windowed, shift, spectrumRe, spectrumIm)

        energy.fill(0)
        for (i in START_INDEX until END_INDEX) {
            energy[i] = spectrumRe[i] * spectrumRe[i] + spectrumIm[i] * spectrumIm[i]
        }

        var weightSum = 0L
        var unweightSum = 0L
        for (c in 0..CHANNELS) {
            val start = FREQ_STARTS[c]
            val w = WEIGHT_STARTS[c]
            for (j in 0 until WIDTHS[c]) {
                // indices past the spectrum only ever carry zero weights
                val k = start + j
                val m = if (k < energy.size) energy[k].toLong() else 0L
                weightSum += WEIGHTS[w + j] * m
                unweightSum += UNWEIGHTS[w + j] * m
            }
            work[c] = weightSum
            weightSum = unweightSum
            unweightSum = 0L
        }
        for (i in 0 until CHANNELS) signal[i] = (sqrt64(work[i + 1]) ushr shift).toInt()

        noiseReduction()
        pcan()
        logScale()
        return signal
    }

    private fun noiseReduction() {
        for (i in 0 until CHANNELS) {
            val smoothing = if (i and 1 == 0) EVEN_SMOOTHING else ODD_SMOOTHING
            val oneMinus = (1L shl NOISE_BITS) - smoothing
            val scaledUp = (signal[i] shl SMOOTHING_BITS).u()
            var est = (((scaledUp * smoothing) + (estimate[i].u() * oneMinus)) ushr NOISE_BITS) and U32
            estimate[i] = est.toInt()
            if (est > scaledUp) est = scaledUp
            val floorValue = (signal[i].u() * MIN_SIGNAL_REMAINING) ushr NOISE_BITS
            val subtracted = (scaledUp - est) ushr SMOOTHING_BITS
            signal[i] = (if (subtracted > floorValue) subtracted else floorValue).toInt()
        }
    }

    private fun pcan() {
        for (i in 0 until CHANNELS) {
            val gain = wideDynamic(estimate[i])
            val snr = (signal[i].u() * gain) ushr SNR_SHIFT
            signal[i] = shrink(snr.toInt())
        }
    }

    private fun logScale() {
        for (i in 0 until CHANNELS) {
            val value = signal[i] shl CORRECTION_BITS
            val logged = if (value.u() > 1L) log(value.u()) else 0L
            signal[i] = minOf(logged, 0xFFFFL).toInt()
        }
    }

    private fun wideDynamic(x: Int): Long {
        val ux = x.u()
        if (ux <= 2L) return GAIN_LUT[ux.toInt()].toLong()
        val interval = msb32(x)
        val base = 4 * interval - 6
        val frac = (if (interval < 11) x shl (11 - interval) else x ushr (interval - 11)) and 0x3FF
        var result = (GAIN_LUT[base + 2] * frac) shr 5
        result += (GAIN_LUT[base + 1].toLong() shl 5).toInt()
        result *= frac
        result = (result + (1 shl 14)) shr 15
        result += GAIN_LUT[base]
        // the C code returns int16 which is then read back as uint32
        return result.toShort().toInt().u()
    }

    private fun shrink(x: Int): Int {
        val ux = x.u()
        return if (ux < (2L shl PCAN_SNR_BITS)) {
            (((ux * ux) and U32) ushr (2 + 2 * PCAN_SNR_BITS - PCAN_OUTPUT_BITS)).toInt()
        } else {
            ((ux ushr (PCAN_SNR_BITS - PCAN_OUTPUT_BITS)) - (1 shl PCAN_OUTPUT_BITS)).toInt()
        }
    }

    private fun log(x: Long): Long {
        val integer = 63 - java.lang.Long.numberOfLeadingZeros(x)
        var frac = (x - (1L shl integer)).toInt()
        frac = if (integer < LOG_SCALE_LOG2) frac shl (LOG_SCALE_LOG2 - integer) else frac shr (integer - LOG_SCALE_LOG2)
        val baseSeg = frac shr (LOG_SCALE_LOG2 - LOG_SEGMENTS_LOG2)
        val segUnit = (1 shl LOG_SCALE_LOG2) shr LOG_SEGMENTS_LOG2
        val c0 = LOG_LUT[baseSeg]
        val c1 = LOG_LUT[baseSeg + 1]
        val relPos = ((c1 - c0) * (frac - segUnit * baseSeg)) shr LOG_SCALE_LOG2
        val log2 = (integer.toLong() shl LOG_SCALE_LOG2) + (frac + c0 + relPos)
        val round = (1L shl LOG_SCALE_LOG2) / 2
        val loge = ((LOG_COEFF * log2 + round) ushr LOG_SCALE_LOG2) and U32
        return (((loge shl SCALE_SHIFT) + round) and U32) ushr LOG_SCALE_LOG2
    }

    /** The real FFT of kissfft built with FIXED_POINT=16, for 512 points. */
    private class RealFft {
        private val n = FFT_SIZE / 2
        private val timeRe = IntArray(FFT_SIZE)
        private val re = IntArray(n)
        private val im = IntArray(n)
        private val twRe = IntArray(n) { floor(0.5 + 32767 * cos(-2 * Math.PI * it / n)).toInt() }
        private val twIm = IntArray(n) { floor(0.5 + 32767 * sin(-2 * Math.PI * it / n)).toInt() }
        private val superRe = IntArray(n / 2) { floor(0.5 + 32767 * cos(superPhase(it))).toInt() }
        private val superIm = IntArray(n / 2) { floor(0.5 + 32767 * sin(superPhase(it))).toInt() }

        private fun superPhase(i: Int) = -Math.PI * ((i + 1).toDouble() / n + 0.5)

        fun transform(input: ShortArray, shift: Int, outRe: IntArray, outIm: IntArray) {
            for (i in input.indices) timeRe[i] = (input[i].toInt() shl shift).toShort().toInt()
            timeRe.fill(0, input.size, FFT_SIZE)
            work(0, 0, 1, n)

            val dcRe = div(re[0], 2)
            val dcIm = div(im[0], 2)
            outRe[0] = s16(dcRe + dcIm)
            outRe[n] = s16(dcRe - dcIm)
            outIm[0] = 0
            outIm[n] = 0
            for (k in 1..n / 2) {
                val pkRe = div(re[k], 2)
                val pkIm = div(im[k], 2)
                val nkRe = div(re[n - k], 2)
                val nkIm = div(s16(-im[n - k]), 2)
                val f1Re = s16(pkRe + nkRe)
                val f1Im = s16(pkIm + nkIm)
                val f2Re = s16(pkRe - nkRe)
                val f2Im = s16(pkIm - nkIm)
                val tRe = sround(f2Re * superRe[k - 1] - f2Im * superIm[k - 1])
                val tIm = sround(f2Re * superIm[k - 1] + f2Im * superRe[k - 1])
                outRe[k] = s16((f1Re + tRe) shr 1)
                outIm[k] = s16((f1Im + tIm) shr 1)
                outRe[n - k] = s16((f1Re - tRe) shr 1)
                outIm[n - k] = s16((tIm - f1Im) shr 1)
            }
        }

        /** kf_work: 256 = 4^4, so only radix-4 butterflies are needed. */
        private fun work(out: Int, src: Int, stride: Int, size: Int) {
            val m = size / 4
            if (m == 1) {
                for (i in 0 until 4) {
                    val s = src + i * stride
                    // the real input is read as interleaved complex pairs
                    re[out + i] = timeRe[2 * s]
                    im[out + i] = timeRe[2 * s + 1]
                }
            } else {
                for (i in 0 until 4) work(out + i * m, src + i * stride, stride * 4, m)
            }
            butterfly(out, stride, m)
        }

        private fun butterfly(start: Int, stride: Int, m: Int) {
            for (k in 0 until m) {
                val a = start + k
                val b = a + m
                val c = a + 2 * m
                val d = a + 3 * m
                for (i in intArrayOf(a, b, c, d)) {
                    re[i] = div(re[i], 4)
                    im[i] = div(im[i], 4)
                }
                val t1 = k * stride
                val s0Re = sround(re[b] * twRe[t1] - im[b] * twIm[t1])
                val s0Im = sround(re[b] * twIm[t1] + im[b] * twRe[t1])
                val t2 = 2 * k * stride
                val s1Re = sround(re[c] * twRe[t2] - im[c] * twIm[t2])
                val s1Im = sround(re[c] * twIm[t2] + im[c] * twRe[t2])
                val t3 = 3 * k * stride
                val s2Re = sround(re[d] * twRe[t3] - im[d] * twIm[t3])
                val s2Im = sround(re[d] * twIm[t3] + im[d] * twRe[t3])

                val s5Re = s16(re[a] - s1Re)
                val s5Im = s16(im[a] - s1Im)
                re[a] = s16(re[a] + s1Re)
                im[a] = s16(im[a] + s1Im)
                val s3Re = s16(s0Re + s2Re)
                val s3Im = s16(s0Im + s2Im)
                val s4Re = s16(s0Re - s2Re)
                val s4Im = s16(s0Im - s2Im)
                re[c] = s16(re[a] - s3Re)
                im[c] = s16(im[a] - s3Im)
                re[a] = s16(re[a] + s3Re)
                im[a] = s16(im[a] + s3Im)
                re[b] = s16(s5Re + s4Im)
                im[b] = s16(s5Im - s4Re)
                re[d] = s16(s5Re - s4Im)
                im[d] = s16(s5Im + s4Re)
            }
        }

        private fun s16(x: Int) = x.toShort().toInt()

        private fun sround(x: Int) = s16((x + (1 shl 14)) shr 15)

        private fun div(x: Int, by: Int) = sround(x * (32767 / by))
    }

    companion object {
        const val WINDOW = 480
        const val STEP = 160
        const val CHANNELS = 40

        /** Raw feature to model input units (microWakeWord's 1/25.6). */
        const val FLOAT_SCALE = 0.0390625f

        private const val FFT_SIZE = 512
        private const val U32 = 0xFFFFFFFFL
        private const val WINDOW_BITS = 12
        private const val FILTERBANK_BITS = 12
        private const val NOISE_BITS = 14
        private const val SMOOTHING_BITS = 10
        private const val PCAN_SNR_BITS = 12
        private const val PCAN_OUTPUT_BITS = 6
        private const val LOG_SCALE_LOG2 = 16
        private const val LOG_SEGMENTS_LOG2 = 7
        private const val LOG_COEFF = 45426L
        private const val SCALE_SHIFT = 6
        private val EVEN_SMOOTHING = (0.025f * (1 shl NOISE_BITS)).toInt().toLong()
        private val ODD_SMOOTHING = (0.06f * (1 shl NOISE_BITS)).toInt().toLong()
        private val MIN_SIGNAL_REMAINING = (0.05f * (1 shl NOISE_BITS)).toInt().toLong()

        // log2(512) + 1 - 1 - 12 / 2
        private const val CORRECTION_BITS = 3
        private const val GAIN_BITS = 21
        private const val SNR_SHIFT = GAIN_BITS - CORRECTION_BITS - PCAN_SNR_BITS

        private fun Int.u() = toLong() and U32

        private fun msb32(x: Int) = 32 - Integer.numberOfLeadingZeros(x)

        private val COEFFICIENTS = IntArray(WINDOW) {
            val arg = (Math.PI.toFloat() * 2.0f / WINDOW.toFloat())
            val v = (0.5 - 0.5 * cos((arg * (it + 0.5f)).toDouble()).toFloat()).toFloat()
            floor(v * (1 shl WINDOW_BITS) + 0.5f).toInt()
        }

        private fun sqrt32(value: Int): Long {
            var num = value.u()
            if (num == 0L) return 0L
            var res = 0L
            var maxBit = 32 - msb32(value)
            maxBit = maxBit or 1
            var bit = 1L shl (31 - maxBit)
            var iterations = (31 - maxBit) / 2 + 1
            while (iterations-- > 0) {
                if (num >= res + bit) {
                    num -= res + bit
                    res = (res ushr 1) + bit
                } else {
                    res = res ushr 1
                }
                bit = bit ushr 2
            }
            if (num > res && res != 0xFFFFL) res++
            return res
        }

        private fun sqrt64(value: Long): Long {
            // filterbank sums stay far below 2^63, so signed arithmetic is exact
            if (value ushr 32 == 0L) return sqrt32(value.toInt())
            var num = value
            var res = 0L
            var maxBit = java.lang.Long.numberOfLeadingZeros(value)
            maxBit = maxBit or 1
            var bit = 1L shl (63 - maxBit)
            var iterations = (63 - maxBit) / 2 + 1
            while (iterations-- > 0) {
                if (num >= res + bit) {
                    num -= res + bit
                    res = (res ushr 1) + bit
                } else {
                    res = res ushr 1
                }
                bit = bit ushr 2
            }
            if (num > res && res != U32) res++
            return res
        }

        // ---- filterbank layout (FilterbankPopulateState) ----

        private val FREQ_STARTS = IntArray(CHANNELS + 1)
        private val WEIGHT_STARTS = IntArray(CHANNELS + 1)
        private val WIDTHS = IntArray(CHANNELS + 1)
        private val WEIGHTS: LongArray
        private val UNWEIGHTS: LongArray
        private val START_INDEX: Int
        private val END_INDEX: Int

        private fun freqToMel(freq: Float): Float = 1127.0f * ln1p(freq / 700.0f)

        init {
            val lower = 125.0f
            val upper = 7500.0f
            val spectrum = FFT_SIZE / 2 + 1
            val channels = CHANNELS + 1
            val block = 4
            val alignment = 2 // 4 bytes / sizeof(int16)
            val melLow = freqToMel(lower)
            val spacing = (freqToMel(upper) - melLow) / channels.toFloat()
            val centres = FloatArray(channels) { melLow + spacing * (it + 1) }
            val hzPerBin = 0.5f * 16000 / (spectrum.toFloat() - 1)
            START_INDEX = (1.5f + lower / hzPerBin).toInt()

            val actualStarts = IntArray(channels)
            val actualWidths = IntArray(channels)
            var chanStart = START_INDEX
            var weightIndex = 0
            var needsZeros = false
            for (chan in 0 until channels) {
                var freq = chanStart
                while (freqToMel(freq * hzPerBin) <= centres[chan]) freq++
                val width = freq - chanStart
                actualStarts[chan] = chanStart
                actualWidths[chan] = width
                if (width == 0) {
                    FREQ_STARTS[chan] = 0
                    WEIGHT_STARTS[chan] = 0
                    WIDTHS[chan] = block
                    if (!needsZeros) {
                        needsZeros = true
                        for (j in 0 until chan) WEIGHT_STARTS[j] += block
                        weightIndex += block
                    }
                } else {
                    val alignedStart = (chanStart / alignment) * alignment
                    val alignedWidth = chanStart - alignedStart + width
                    val padded = (((alignedWidth - 1) / block) + 1) * block
                    FREQ_STARTS[chan] = alignedStart
                    WEIGHT_STARTS[chan] = weightIndex
                    WIDTHS[chan] = padded
                    weightIndex += padded
                }
                chanStart = freq
            }

            WEIGHTS = LongArray(weightIndex)
            UNWEIGHTS = LongArray(weightIndex)
            var end = 0
            for (chan in 0 until channels) {
                var freq = actualStarts[chan]
                val offset = freq - FREQ_STARTS[chan]
                val denom = if (chan == 0) melLow else centres[chan - 1]
                repeat(actualWidths[chan]) { j ->
                    val weight = (centres[chan] - freqToMel(freq * hzPerBin)) / (centres[chan] - denom)
                    val at = WEIGHT_STARTS[chan] + offset + j
                    WEIGHTS[at] = floor(weight * (1 shl FILTERBANK_BITS) + 0.5f).toLong()
                    UNWEIGHTS[at] = floor((1.0f - weight) * (1 shl FILTERBANK_BITS) + 0.5f).toLong()
                    freq++
                }
                if (freq > end) end = freq
            }
            END_INDEX = end
        }

        // ---- PCAN gain table (PcanGainControlPopulateState) ----

        private val GAIN_LUT: IntArray = IntArray(125).also { lut ->
            val inputBits = SMOOTHING_BITS - CORRECTION_BITS
            fun gain(x: Int): Int {
                val asFloat = x.u().toFloat() / (1L shl inputBits).toFloat()
                val g = (1L shl GAIN_BITS).toFloat() * (asFloat + 80.0f).pow(-0.95f)
                return if (g > 32767f) 32767 else (g + 0.5f).toInt().toShort().toInt()
            }
            lut[0] = gain(0)
            lut[1] = gain(1)
            for (interval in 2..32) {
                val x0 = 1 shl (interval - 1)
                val x1 = x0 + (x0 shr 1)
                val x2 = if (interval == 32) x0 + (x0 - 1) else 2 * x0
                val y0 = gain(x0)
                val y1 = gain(x1)
                val y2 = gain(x2)
                val diff1 = y1 - y0
                val diff2 = y2 - y0
                val a1 = 4 * diff1 - diff2
                val a2 = diff2 - a1
                lut[4 * interval - 6] = y0
                lut[4 * interval - 6 + 1] = a1.toShort().toInt()
                lut[4 * interval - 6 + 2] = a2.toShort().toInt()
            }
        }

        private val LOG_LUT = intArrayOf(
            0, 224, 442, 654, 861, 1063, 1259, 1450, 1636, 1817, 1992, 2163,
            2329, 2490, 2646, 2797, 2944, 3087, 3224, 3358, 3487, 3611, 3732, 3848,
            3960, 4068, 4172, 4272, 4368, 4460, 4549, 4633, 4714, 4791, 4864, 4934,
            5001, 5063, 5123, 5178, 5231, 5280, 5326, 5368, 5408, 5444, 5477, 5507,
            5533, 5557, 5578, 5595, 5610, 5622, 5631, 5637, 5640, 5641, 5638, 5633,
            5626, 5615, 5602, 5586, 5568, 5547, 5524, 5498, 5470, 5439, 5406, 5370,
            5332, 5291, 5249, 5203, 5156, 5106, 5054, 5000, 4944, 4885, 4825, 4762,
            4697, 4630, 4561, 4490, 4416, 4341, 4264, 4184, 4103, 4020, 3935, 3848,
            3759, 3668, 3575, 3481, 3384, 3286, 3186, 3084, 2981, 2875, 2768, 2659,
            2549, 2437, 2323, 2207, 2090, 1971, 1851, 1729, 1605, 1480, 1353, 1224,
            1094, 963, 830, 695, 559, 421, 282, 142, 0, 0,
        )
    }
}
