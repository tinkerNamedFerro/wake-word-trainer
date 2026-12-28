package wwt.model

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** One training window: `Spec.WINDOW_FRAMES` x 40 features, its label and weight. */
class Sample(val features: FloatArray, val label: Float, val weight: Float)

/** Adam training with batch normalisation over the batch. */
class Backprop(private val net: MixedNet, private val parallel: Parallel) {
    private val params = net.params
    private val index = params.withIndex().associate { it.value to it.index }
    private val grads = Array(parallel.threads) { params.map { FloatArray(it.value.size) } }
    private var step = 0

    /** Mean weighted cross entropy of the batch; with [learningRate] 0 only the gradients are kept. */
    fun train(batch: List<Sample>, learningRate: Float): Float {
        val n = batch.size
        for (g in grads) for (a in g) a.fill(0f)

        // ---- forward, stage by stage because batch norm couples the examples ----
        val convOut = arrayOfNulls<FloatArray>(n)
        parallel.forEach(n) { i, _ -> convOut[i] = net.convForward(batch[i].features, Spec.WINDOW_FRAMES) }

        val inputs = ArrayList<Array<FloatArray?>>() // input of each block
        val dws = ArrayList<Array<FloatArray?>>()
        val linears = ArrayList<Array<FloatArray?>>() // pointwise output before batch norm
        val stats = ArrayList<Pair<FloatArray, FloatArray>>() // mean, 1 / std
        var current = convOut
        for (block in net.blocks) {
            val x = current
            val dw = arrayOfNulls<FloatArray>(n)
            val lin = arrayOfNulls<FloatArray>(n)
            parallel.forEach(n) { i, _ ->
                dw[i] = net.depthwiseForward(block, x[i]!!)
                lin[i] = net.pointwiseForward(block, dw[i]!!)
            }
            val (mean, variance) = moments(lin)
            val inv = FloatArray(Spec.FILTERS) { 1f / sqrt(variance[it] + BN_EPS) }
            if (learningRate > 0) {
                for (o in 0 until Spec.FILTERS) {
                    block.runningMean[o] += (1 - MOMENTUM) * (mean[o] - block.runningMean[o])
                    block.runningVar[o] += (1 - MOMENTUM) * (variance[o] - block.runningVar[o])
                }
            }
            val out = arrayOfNulls<FloatArray>(n)
            parallel.forEach(n) { i, _ -> out[i] = lin[i]!!.copyOf().also { net.normalise(block, it, mean, inv) } }
            inputs.add(x)
            dws.add(dw)
            linears.add(lin)
            stats.add(mean to inv)
            current = out
        }

        // ---- head and loss ----
        val top = current
        var loss = 0f
        var grad = arrayOfNulls<FloatArray>(n) // d loss / d block output
        val losses = FloatArray(n)
        val dLogit = FloatArray(n)
        parallel.forEach(n) { i, w ->
            val s = batch[i]
            val h = top[i]!!
            val z = net.head(h, 0)
            // log(1 + e^-z) form that does not overflow
            losses[i] = s.weight * (max(z, 0f) - z * s.label + ln(1f + kotlin.math.exp(-abs(z))))
            val d = s.weight * (sigmoid(z) - s.label) / n
            dLogit[i] = d
            axpy(d, h, 0, grads[w][index[net.dense]!!], 0, net.dense.value.size)
            grads[w][index[net.denseBias]!!][0] += d
            grad[i] = FloatArray(h.size).also { g -> axpy(d, net.dense.value, 0, g, 0, net.dense.value.size) }
        }
        for (l in losses) loss += l / n

        // ---- backward ----
        for (b in net.blocks.indices.reversed()) {
            val block = net.blocks[b]
            val (mean, inv) = stats[b]
            val lin = linears[b]
            val out = if (b == net.blocks.lastIndex) top else inputs[b + 1]
            val gOut = grad
            val gammaAt = index[block.gamma]!!
            val betaAt = index[block.beta]!!

            // relu, then the batch norm: first through gamma and beta
            val gHat = arrayOfNulls<FloatArray>(n) // d loss / d normalised value
            parallel.forEach(n) { i, w ->
                val g = gOut[i]!!
                val o = out[i]!!
                val x = lin[i]!!
                val gg = grads[w][gammaAt]
                val gb = grads[w][betaAt]
                val hat = FloatArray(g.size)
                var k = 0
                while (k < g.size) {
                    for (c in 0 until Spec.FILTERS) {
                        val d = if (o[k] > 0) g[k] else 0f
                        gg[c] += d * (x[k] - mean[c]) * inv[c]
                        gb[c] += d
                        hat[k] = d * block.gamma.value[c]
                        k++
                    }
                }
                gHat[i] = hat
            }
            // then through the batch statistics
            val sumG = DoubleArray(Spec.FILTERS)
            val sumGx = DoubleArray(Spec.FILTERS)
            var count = 0
            for (i in 0 until n) {
                val hat = gHat[i]!!
                val x = lin[i]!!
                var k = 0
                while (k < hat.size) {
                    for (c in 0 until Spec.FILTERS) {
                        sumG[c] += hat[k].toDouble()
                        sumGx[c] += (hat[k] * (x[k] - mean[c]) * inv[c]).toDouble()
                        k++
                    }
                }
                count += hat.size / Spec.FILTERS
            }
            val meanG = FloatArray(Spec.FILTERS) { (sumG[it] / count).toFloat() }
            val meanGx = FloatArray(Spec.FILTERS) { (sumGx[it] / count).toFloat() }

            val next = arrayOfNulls<FloatArray>(n)
            val x = inputs[b]
            val dw = dws[b]
            val pwAt = index[block.pointwise]!!
            parallel.forEach(n) { i, w ->
                val hat = gHat[i]!!
                val value = lin[i]!!
                val gLin = FloatArray(hat.size)
                var k = 0
                while (k < hat.size) {
                    for (c in 0 until Spec.FILTERS) {
                        gLin[k] = inv[c] * (hat[k] - meanG[c] - (value[k] - mean[c]) * inv[c] * meanGx[c])
                        k++
                    }
                }
                // pointwise
                val d = dw[i]!!
                val ci = block.inChannels
                val steps = d.size / ci
                val gPw = grads[w][pwAt]
                val gd = FloatArray(d.size)
                for (t in 0 until steps) {
                    for (o in 0 until Spec.FILTERS) {
                        val g = gLin[t * Spec.FILTERS + o]
                        if (g == 0f) continue
                        axpy(g, d, t * ci, gPw, o * ci, ci)
                        axpy(g, block.pointwise.value, o * ci, gd, t * ci, ci)
                    }
                }
                // depthwise
                val input = x[i]!!
                val gx = FloatArray(input.size)
                for (br in block.branches) {
                    val shift = block.maxKernel - br.kernel
                    val gw = grads[w][index[br.weight]!!]
                    val gb = grads[w][index[br.bias]!!]
                    val wv = br.weight.value
                    for (t in 0 until steps) {
                        val at = t * ci + br.first
                        for (c in 0 until br.channels) gb[c] += gd[at + c]
                        for (j in 0 until br.kernel) {
                            val from = (t + shift + j) * ci + br.first
                            val wj = j * br.channels
                            for (c in 0 until br.channels) {
                                gw[wj + c] += gd[at + c] * input[from + c]
                                gx[from + c] += gd[at + c] * wv[wj + c]
                            }
                        }
                    }
                }
                next[i] = gx
            }
            grad = next
        }

        // first convolution
        val convAt = index[net.conv]!!
        val gradConv = grad
        parallel.forEach(n) { i, w ->
            val g = gradConv[i]!!
            val out = convOut[i]!!
            val x = batch[i].features
            val gw = grads[w][convAt]
            val span = Spec.CONV_KERNEL * Spec.FEATURES
            val steps = out.size / Spec.CONV_FILTERS
            for (t in 0 until steps) {
                for (o in 0 until Spec.CONV_FILTERS) {
                    val at = t * Spec.CONV_FILTERS + o
                    if (out[at] <= 0 || g[at] == 0f) continue
                    axpy(g[at], x, t * Spec.STRIDE * Spec.FEATURES, gw, o * span, span)
                }
            }
        }

        for (w in 1 until grads.size) {
            for (p in params.indices) {
                val into = grads[0][p]
                val from = grads[w][p]
                for (i in into.indices) into[i] += from[i]
            }
        }
        if (learningRate > 0) adam(learningRate)
        return loss
    }

    /** Gradient of one parameter from the last [train] call. */
    fun gradient(p: Param): FloatArray = grads[0][index[p]!!]

    private fun adam(rate: Float) {
        step++
        val c1 = 1f - 0.9f.pow(step)
        val c2 = 1f - 0.999f.pow(step)
        params.forEachIndexed { at, p ->
            val g = grads[0][at]
            for (i in p.value.indices) {
                p.m[i] = 0.9f * p.m[i] + 0.1f * g[i]
                p.v[i] = 0.999f * p.v[i] + 0.001f * g[i] * g[i]
                p.value[i] -= rate * (p.m[i] / c1) / (sqrt(p.v[i] / c2) + 1e-7f)
            }
        }
    }

    /** Sets the inference statistics of batch norm from the given examples, layer by layer. */
    fun calibrateNorm(samples: List<Sample>) {
        var current = arrayOfNulls<FloatArray>(samples.size)
        parallel.forEach(samples.size) { i, _ -> current[i] = net.convForward(samples[i].features, Spec.WINDOW_FRAMES) }
        for (block in net.blocks) {
            val x = current
            val lin = arrayOfNulls<FloatArray>(samples.size)
            parallel.forEach(samples.size) { i, _ -> lin[i] = net.pointwiseForward(block, net.depthwiseForward(block, x[i]!!)) }
            val (mean, variance) = moments(lin)
            mean.copyInto(block.runningMean)
            variance.copyInto(block.runningVar)
            val inv = FloatArray(Spec.FILTERS) { 1f / sqrt(variance[it] + BN_EPS) }
            parallel.forEach(samples.size) { i, _ -> net.normalise(block, lin[i]!!, mean, inv) }
            current = lin
        }
    }

    private fun moments(values: Array<FloatArray?>): Pair<FloatArray, FloatArray> {
        val sum = DoubleArray(Spec.FILTERS)
        val squares = DoubleArray(Spec.FILTERS)
        var count = 0
        for (v in values) {
            var k = 0
            while (k < v!!.size) {
                for (c in 0 until Spec.FILTERS) {
                    val x = v[k++].toDouble()
                    sum[c] += x
                    squares[c] += x * x
                }
            }
            count += v.size / Spec.FILTERS
        }
        val mean = FloatArray(Spec.FILTERS) { (sum[it] / count).toFloat() }
        val variance = FloatArray(Spec.FILTERS) {
            max(0.0, squares[it] / count - (sum[it] / count) * (sum[it] / count)).toFloat()
        }
        return mean to variance
    }

    private companion object {
        const val MOMENTUM = 0.95f
    }
}
