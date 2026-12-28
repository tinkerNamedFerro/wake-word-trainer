package wwt.train

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import wwt.model.BN_EPS
import wwt.model.MixedNet
import wwt.model.Spec

@Serializable
data class PatchLayer(
    val name: String,
    val kind: String,
    val shape: List<Int>,
    val weightOffset: Int,
    val weightScaleOffset: Int,
    val biasOffset: Int,
    val biasScaleOffset: Int,
    val channels: Int,
    val inGroup: String,
    val outGroup: String,
)

@Serializable
data class PatchGroup(
    val name: String,
    val signed: Boolean,
    val scaleOffsets: List<Int>,
    val zeroOffsets: List<Int>,
)

@Serializable
data class PatchMap(
    val templateBytes: Int,
    val templateSha256: String,
    val inputScale: Float,
    val inputZero: Int,
    val layers: List<PatchLayer>,
    val groups: List<PatchGroup>,
)

@Serializable
data class MicroSettings(
    @kotlinx.serialization.SerialName("probability_cutoff") val probabilityCutoff: Float,
    @kotlinx.serialization.SerialName("sliding_window_size") val slidingWindowSize: Int = 5,
    @kotlinx.serialization.SerialName("feature_step_size") val featureStepSize: Int = 10,
)

/** The json file that goes with the model to the loader. */
@Serializable
data class Manifest(
    val type: String = "micro",
    @kotlinx.serialization.SerialName("wake_word") val wakeWord: String,
    val model: String,
    val version: Int = 2,
    val micro: MicroSettings,
) {
    fun toJson(): String = JSON.encodeToString(serializer(), this)

    companion object {
        private val JSON = Json { encodeDefaults = true; prettyPrint = true; ignoreUnknownKeys = true }

        fun parse(text: String): Manifest = JSON.decodeFromString(serializer(), text)
    }
}

/** min and max seen at each patched layer's output. */
class Ranges {
    private val lo = HashMap<String, Float>()
    private val hi = HashMap<String, Float>()

    @Synchronized
    fun add(layer: String, values: FloatArray) {
        var a = lo[layer] ?: 0f
        var b = hi[layer] ?: 0f
        for (v in values) {
            if (v < a) a = v
            if (v > b) b = v
        }
        lo[layer] = a
        hi[layer] = b
    }

    fun min(layer: String) = lo.getValue(layer)

    fun max(layer: String) = hi.getValue(layer)
}

/**
 * Writes trained weights into the converter-made int8 template
 * (tools/build_template.py). The graph stays exactly as TFLite's converter built
 * it; only weights, biases and quantisation scales change.
 */
class Exporter(private val template: ByteArray, private val map: PatchMap) {
    init {
        require(template.size == map.templateBytes && sha256(template) == map.templateSha256) {
            "template.tflite does not belong to patchmap.json; rebuild both"
        }
    }

    private class Folded(val weights: FloatArray, val bias: FloatArray)

    /** Model weights as the converter lays them out, with batch norm folded in. */
    private fun folded(net: MixedNet): Map<String, Folded> {
        val out = HashMap<String, Folded>()
        out[net.conv.name] = Folded(net.conv.value, FloatArray(Spec.CONV_FILTERS))
        for (block in net.blocks) {
            for (br in block.branches) out[br.weight.name] = Folded(br.weight.value, br.bias.value)
            val w = FloatArray(block.pointwise.value.size)
            val b = FloatArray(Spec.FILTERS)
            val per = block.inChannels
            for (o in 0 until Spec.FILTERS) {
                val s = block.gamma.value[o] / kotlin.math.sqrt(block.runningVar[o] + BN_EPS)
                for (i in 0 until per) w[o * per + i] = block.pointwise.value[o * per + i] * s
                b[o] = block.beta.value[o] - block.runningMean[o] * s
            }
            out[block.pointwise.name] = Folded(w, b)
        }
        out[net.dense.name] = Folded(net.dense.value, net.denseBias.value)
        return out
    }

    /** @param calibration feature windows the activation scales are measured on */
    fun export(net: MixedNet, calibration: List<FloatArray>): ByteArray {
        require(calibration.isNotEmpty()) { "no calibration windows" }
        val ranges = Ranges()
        for (w in calibration) net.scores(w) { layer, values -> ranges.add(layer, values) }

        val bytes = template.copyOf()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        val scales = hashMapOf("input" to map.inputScale)
        for (group in map.groups) {
            val layers = map.layers.filter { it.outGroup == group.name }
            check(layers.isNotEmpty()) { "no layer feeds ${group.name}" }
            var lo = 0f
            var hi = 0f
            for (l in layers) {
                // a depthwise block's branches share one output tensor
                val tapped = tapName(net, l.name)
                lo = minOf(lo, ranges.min(tapped))
                hi = maxOf(hi, ranges.max(tapped))
            }
            if (!group.signed) lo = 0f
            val scale = maxOf((hi - lo) / 255f, 1e-8f)
            val zero = (-128 - lo / scale).roundToInt().coerceIn(-128, 127)
            scales[group.name] = scale
            for (at in group.scaleOffsets) buf.putFloat(at, scale)
            for (at in group.zeroOffsets) buf.putLong(at, zero.toLong())
        }

        val weights = folded(net)
        for (layer in map.layers) {
            val f = weights.getValue(layer.name)
            val count = layer.shape.fold(1, Int::times)
            check(f.weights.size == count) { "${layer.name}: ${f.weights.size} weights, template has $count" }
            val inScale = scales.getValue(layer.inGroup)
            val channels = layer.channels
            // which channel a weight belongs to depends on the op's layout
            val perChannel = count / channels
            val depthwise = layer.kind == "depthwise"
            fun channel(i: Int) = if (depthwise) i % channels else i / perChannel

            val scale = FloatArray(channels) { 1e-9f }
            for (i in 0 until count) {
                val c = channel(i)
                scale[c] = maxOf(scale[c], abs(f.weights[i]) / 127f)
            }
            // a bias must still fit in 32 bits
            for (c in 0 until channels) scale[c] = maxOf(scale[c], abs(f.bias[c]) / (inScale * 1e9f))
            for (i in 0 until count) {
                bytes[layer.weightOffset + i] = (f.weights[i] / scale[channel(i)]).roundToInt().coerceIn(-127, 127).toByte()
            }
            for (c in 0 until channels) {
                val biasScale = inScale * scale[c]
                buf.putFloat(layer.weightScaleOffset + 4 * c, scale[c])
                buf.putFloat(layer.biasScaleOffset + 4 * c, biasScale)
                buf.putInt(layer.biasOffset + 4 * c, (f.bias[c] / biasScale.toDouble()).toLong().toInt())
            }
        }
        return bytes
    }

    /** [MixedNet.scores] reports one output per depthwise block, under its first branch. */
    private fun tapName(net: MixedNet, layer: String): String {
        for (block in net.blocks) {
            if (block.branches.any { it.weight.name == layer }) return block.branches.first().weight.name
        }
        return layer
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }

        fun of(template: ByteArray, patchMapJson: String): Exporter =
            Exporter(template, JSON.decodeFromString(PatchMap.serializer(), patchMapJson))

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
