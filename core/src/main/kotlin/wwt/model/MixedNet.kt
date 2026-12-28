package wwt.model

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.random.Random

/*
 * microWakeWord's MixedNet with the notebook defaults, the only architecture the
 * DSP loader takes. Must stay in step with tools/build_template.py:
 *
 *   conv (5 x 40 -> 32, stride 3) relu
 *   4 x [ depthwise in time (mixed kernels) -> 1x1 conv (64) -> batch norm -> relu ]
 *   flatten 17 steps x 64 -> 1 logit
 *
 * Weights are stored in the layouts the TFLite ops use, so export is a copy.
 * Sequences are time-major: value[t * channels + c].
 */
object Spec {
    const val FEATURES = 40
    const val STRIDE = 3
    const val CONV_KERNEL = 5
    const val CONV_FILTERS = 32
    const val FILTERS = 64
    val KERNELS = listOf(intArrayOf(5), intArrayOf(7, 11), intArrayOf(9, 15), intArrayOf(23))

    /**
     * Channels of the last layer the head actually learns from. The rest are held
     * at zero so the exporter can put headroom weights on them; without those,
     * LibreWakeWord's DSP conversion overflows on confident "no" (see Exporter).
     */
    const val LIVE_CHANNELS = 48

    /** Time steps the head sees. */
    const val HEAD_STEPS = 17

    /** Feature frames (10 ms each) that decide one output. */
    val WINDOW_FRAMES = (HEAD_STEPS + KERNELS.sumOf { it.max() - 1 } - 1) * STRIDE + CONV_KERNEL

    /** Conv outputs produced by one window. */
    fun convSteps(frames: Int) = if (frames < CONV_KERNEL) 0 else (frames - CONV_KERNEL) / STRIDE + 1
}

class Param(val name: String, size: Int) {
    val value = FloatArray(size)
    val m = FloatArray(size)
    val v = FloatArray(size)
}

/** One depthwise kernel size over `channels` of the input, starting at `first`. */
class Branch(val kernel: Int, val first: Int, val channels: Int, val weight: Param, val bias: Param)

class Block(val inChannels: Int, val branches: List<Branch>, val pointwise: Param, val gamma: Param, val beta: Param) {
    val maxKernel = branches.maxOf { it.kernel }
    val runningMean = FloatArray(Spec.FILTERS)
    val runningVar = FloatArray(Spec.FILTERS) { 1f }
}

internal fun dot(a: FloatArray, ai: Int, b: FloatArray, bi: Int, n: Int): Float {
    var s0 = 0f
    var s1 = 0f
    var s2 = 0f
    var s3 = 0f
    var i = 0
    while (i + 3 < n) {
        s0 += a[ai + i] * b[bi + i]
        s1 += a[ai + i + 1] * b[bi + i + 1]
        s2 += a[ai + i + 2] * b[bi + i + 2]
        s3 += a[ai + i + 3] * b[bi + i + 3]
        i += 4
    }
    var s = s0 + s1 + s2 + s3
    while (i < n) {
        s += a[ai + i] * b[bi + i]
        i++
    }
    return s
}

/** y += scale * x */
internal fun axpy(scale: Float, x: FloatArray, xi: Int, y: FloatArray, yi: Int, n: Int) {
    for (i in 0 until n) y[yi + i] += scale * x[xi + i]
}

fun sigmoid(x: Float): Float = 1f / (1f + exp(-x))

const val BN_EPS = 1e-3f

class MixedNet private constructor() {
    val conv = Param("conv1", Spec.CONV_FILTERS * Spec.CONV_KERNEL * Spec.FEATURES)
    val blocks: List<Block>
    val dense = Param("dense1", Spec.HEAD_STEPS * Spec.FILTERS)
    val denseBias = Param("dense1_bias", 1)

    init {
        var depthwise = 0
        var pointwise = 1
        var channels = Spec.CONV_FILTERS
        blocks = Spec.KERNELS.map { kernels ->
            val per = channels / kernels.size
            val branches = kernels.mapIndexed { i, k ->
                depthwise++
                Branch(k, i * per, per, Param("depthwise$depthwise", k * per), Param("depthwise${depthwise}_bias", per))
            }
            pointwise++
            val block = Block(
                channels,
                branches,
                Param("conv$pointwise", Spec.FILTERS * channels),
                Param("conv${pointwise}_gamma", Spec.FILTERS),
                Param("conv${pointwise}_beta", Spec.FILTERS),
            )
            channels = Spec.FILTERS
            block
        }
    }

    constructor(seed: Int) : this() {
        val rng = Random(seed)
        fun init(p: Param, fanIn: Int) {
            val limit = sqrt(6f / fanIn)
            for (i in p.value.indices) p.value[i] = (rng.nextFloat() * 2 - 1) * limit
        }
        init(conv, Spec.CONV_KERNEL * Spec.FEATURES)
        for (b in blocks) {
            // depthwise starts near a moving average so the signal keeps its scale
            for (br in b.branches) for (i in br.weight.value.indices) {
                br.weight.value[i] = (rng.nextFloat() * 2 - 1) * sqrt(3f / br.kernel)
            }
            init(b.pointwise, b.inChannels)
            b.gamma.value.fill(1f)
        }
        init(dense, Spec.HEAD_STEPS * Spec.FILTERS * 4)
        denseBias.value[0] = -2f
    }

    val params: List<Param>
        get() = buildList {
            add(conv)
            for (b in blocks) {
                for (br in b.branches) {
                    add(br.weight)
                    add(br.bias)
                }
                add(b.pointwise)
                add(b.gamma)
                add(b.beta)
            }
            add(dense)
            add(denseBias)
        }

    // ---- layers, forward ----

    internal fun convForward(x: FloatArray, frames: Int): FloatArray {
        val steps = Spec.convSteps(frames)
        val span = Spec.CONV_KERNEL * Spec.FEATURES
        val out = FloatArray(steps * Spec.CONV_FILTERS)
        for (t in 0 until steps) {
            val base = t * Spec.STRIDE * Spec.FEATURES
            for (o in 0 until Spec.CONV_FILTERS) {
                val v = dot(conv.value, o * span, x, base, span)
                out[t * Spec.CONV_FILTERS + o] = if (v > 0) v else 0f
            }
        }
        return out
    }

    internal fun depthwiseForward(block: Block, x: FloatArray): FloatArray {
        val c = block.inChannels
        val steps = (x.size / c - block.maxKernel + 1).coerceAtLeast(0)
        val out = FloatArray(steps * c)
        for (br in block.branches) {
            // shorter kernels look at the most recent frames
            val shift = block.maxKernel - br.kernel
            val w = br.weight.value
            for (t in 0 until steps) {
                val at = t * c + br.first
                br.bias.value.copyInto(out, at)
                for (j in 0 until br.kernel) {
                    val from = (t + shift + j) * c + br.first
                    val wj = j * br.channels
                    for (i in 0 until br.channels) out[at + i] += w[wj + i] * x[from + i]
                }
            }
        }
        return out
    }

    internal fun pointwiseForward(block: Block, x: FloatArray): FloatArray {
        val c = block.inChannels
        val steps = x.size / c
        val out = FloatArray(steps * Spec.FILTERS)
        val w = block.pointwise.value
        for (t in 0 until steps) {
            for (o in 0 until Spec.FILTERS) out[t * Spec.FILTERS + o] = dot(w, o * c, x, t * c, c)
        }
        return out
    }

    /** Normalises in place with the given statistics, then applies relu. */
    internal fun normalise(block: Block, x: FloatArray, mean: FloatArray, invStd: FloatArray) {
        val g = block.gamma.value
        val b = block.beta.value
        val live = if (block === blocks.last()) Spec.LIVE_CHANNELS else Spec.FILTERS
        var i = 0
        while (i < x.size) {
            for (o in 0 until Spec.FILTERS) {
                val v = (x[i] - mean[o]) * invStd[o] * g[o] + b[o]
                x[i] = if (o < live && v > 0) v else 0f
                i++
            }
        }
    }

    internal fun head(x: FloatArray, step: Int): Float =
        dot(dense.value, 0, x, step * Spec.FILTERS, dense.value.size) + denseBias.value[0]

    /**
     * Probabilities over a whole feature sequence (frames x 40, flattened), one
     * per 30 ms from the first full window on: what a streaming run would give.
     * [tap] sees the output of each patched layer, for calibration.
     */
    fun scores(features: FloatArray, tap: ((String, FloatArray) -> Unit)? = null): FloatArray {
        val frames = features.size / Spec.FEATURES
        if (frames < Spec.WINDOW_FRAMES) return FloatArray(0)
        var x = convForward(features, frames)
        tap?.invoke(conv.name, x)
        for (block in blocks) {
            val dw = depthwiseForward(block, x)
            tap?.invoke(block.branches.first().weight.name, dw)
            x = pointwiseForward(block, dw)
            val inv = FloatArray(Spec.FILTERS) { 1f / sqrt(block.runningVar[it] + BN_EPS) }
            normalise(block, x, block.runningMean, inv)
            tap?.invoke(block.pointwise.name, x)
        }
        val steps = x.size / Spec.FILTERS - Spec.HEAD_STEPS + 1
        val logits = FloatArray(steps) { head(x, it) }
        tap?.invoke(dense.name, logits)
        return FloatArray(steps) { sigmoid(logits[it]) }
    }

    fun save(file: File) {
        file.parentFile?.mkdirs()
        DataOutputStream(file.outputStream().buffered()).use { out ->
            out.writeInt(MAGIC)
            for (p in params) for (v in p.value) out.writeFloat(v)
            for (b in blocks) {
                for (v in b.runningMean) out.writeFloat(v)
                for (v in b.runningVar) out.writeFloat(v)
            }
        }
    }

    companion object {
        private const val MAGIC = 0x57574d31 // "WWM1"

        fun load(file: File): MixedNet {
            val net = MixedNet()
            DataInputStream(file.inputStream().buffered()).use { input ->
                require(input.readInt() == MAGIC) { "${file.name} is not a model file" }
                for (p in net.params) for (i in p.value.indices) p.value[i] = input.readFloat()
                for (b in net.blocks) {
                    for (i in b.runningMean.indices) b.runningMean[i] = input.readFloat()
                    for (i in b.runningVar.indices) b.runningVar[i] = input.readFloat()
                }
            }
            return net
        }
    }
}
