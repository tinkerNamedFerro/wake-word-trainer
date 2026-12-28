package wwt

import java.io.File
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import wwt.model.Backprop
import wwt.model.MixedNet
import wwt.model.Parallel
import wwt.model.Sample
import wwt.model.Spec
import wwt.train.Exporter

class ModelTest {
    private fun samples(n: Int, seed: Int = 3): List<Sample> {
        val rng = Random(seed)
        return List(n) { i ->
            Sample(
                FloatArray(Spec.WINDOW_FRAMES * Spec.FEATURES) { rng.nextFloat() * 2f },
                label = (i % 2).toFloat(),
                weight = 1f + 0.5f * (i % 3),
            )
        }
    }

    @Test
    fun windowMatchesTheTemplateArchitecture() {
        assertEquals(203, Spec.WINDOW_FRAMES)
        assertEquals(1, MixedNet(1).scores(samples(1)[0].features).size)
        // three more frames, one more output
        assertEquals(2, MixedNet(1).scores(FloatArray(206 * 40)).size)
        assertEquals(0, MixedNet(1).scores(FloatArray(202 * 40)).size)
    }

    /** Back-propagation against finite differences, for every layer including batch norm. */
    @Test
    fun gradientsMatchNumericalOnes() {
        val batch = samples(4)
        val net = MixedNet(5)
        Parallel(2).use { parallel ->
            val backprop = Backprop(net, parallel)
            backprop.train(batch, 0f)
            val analytic = net.params.map { backprop.gradient(it).copyOf() }
            var checked = 0
            var agreed = 0
            val report = StringBuilder()
            net.params.forEachIndexed { at, p ->
                // the entries that matter most are the ones finite differences can resolve
                val top = analytic[at].indices.sortedByDescending { abs(analytic[at][it]) }.take(4)
                for (i in top) {
                    val g = analytic[at][i]
                    if (abs(g) < 2e-3f) continue
                    val keep = p.value[i]
                    val eps = 2e-3f
                    p.value[i] = keep + eps
                    val up = backprop.train(batch, 0f)
                    p.value[i] = keep - eps
                    val down = backprop.train(batch, 0f)
                    p.value[i] = keep
                    val numeric = (up - down) / (2 * eps)
                    checked++
                    if (abs(numeric - g) <= 0.12f * maxOf(abs(g), abs(numeric))) agreed++
                    else report.appendLine("${p.name}[$i]: analytic $g numeric $numeric")
                }
            }
            assertTrue("too few gradients checked: $checked", checked >= 30)
            // relu kinks spoil the odd finite difference; a wrong formula spoils a whole layer
            assertTrue("$agreed of $checked agree\n$report", agreed >= checked * 0.92)
        }
    }

    @Test
    fun learnsASimpleDifference() {
        val rng = Random(9)
        // commands have a rising tone across the channels, the rest the same energy falling
        fun sample(positive: Boolean): Sample {
            val x = FloatArray(Spec.WINDOW_FRAMES * Spec.FEATURES) { rng.nextFloat() * 3f }
            val start = 120 + rng.nextInt(20)
            for (t in 0 until 50) {
                val c = if (positive) t * 40 / 50 else 39 - t * 40 / 50
                x[(start + t) * 40 + c] += 12f
            }
            return Sample(x, if (positive) 1f else 0f, 1f)
        }
        val net = MixedNet(2)
        Parallel().use { parallel ->
            val backprop = Backprop(net, parallel)
            repeat(150) { backprop.train(List(24) { sample(it % 2 == 0) }, 0.003f) }
            backprop.calibrateNorm(List(100) { sample(it % 2 == 0) })
        }
        var right = 0
        repeat(100) {
            val s = sample(it % 2 == 0)
            if ((net.scores(s.features)[0] > 0.5f) == (s.label == 1f)) right++
        }
        assertTrue("$right of 100", right >= 90)
    }

    /**
     * LibreWakeWord's DSP conversion sums the head in 32 bits. No input, however
     * unlikely, may overflow it, even for a head with heavily one-sided weights.
     */
    @Test
    fun exportedModelsCannotOverflowTheDspConversion() {
        val assets = File(System.getProperty("assets"))
        val exporter = Exporter.of(
            File(assets, "template.tflite").readBytes(),
            File(assets, "patchmap.json").readText(),
        )
        val calibration = samples(8).map { it.features }
        for ((skew, bias) in listOf(0f to -2f, -1.5f to -60f, -3f to 25f, 2f to 5f)) {
            val net = MixedNet(4)
            val rng = Random(11)
            for (i in net.dense.value.indices) net.dense.value[i] = rng.nextFloat() * 2 - 1 + skew
            net.denseBias.value[0] = bias
            val tflite = exporter.export(net, calibration)
            val load = exporter.headLoad(tflite)
            assertTrue("skew $skew bias $bias: $load", load > 0 && load < 0.9)
            assertTrue(!exporter.unsafeForDsp(tflite))
        }
    }

    @Test
    fun theOverflowCheckSeesAnUnsafeHead() {
        // evidence spread over all 17 steps, nothing to set the headroom: what failed on the phone's converter
        val spread = IntArray(17 * 64) { -20 }
        assertTrue(Exporter.headLoad(spread, 0) > 1)
    }

    @Test
    fun headroomChannelsStayZero() {
        val net = MixedNet(5)
        var seen = false
        val last = net.blocks.last().pointwise.name
        net.scores(samples(1)[0].features) { layer, out ->
            if (layer != last) return@scores
            seen = true
            for (i in out.indices) if (i % Spec.FILTERS >= Spec.LIVE_CHANNELS) assertEquals(0f, out[i])
        }
        assertTrue(seen)
    }

    @Test
    fun savesAndLoads() {
        val net = MixedNet(7)
        val file = File.createTempFile("net", ".wwm").apply { deleteOnExit() }
        net.save(file)
        val x = samples(1)[0].features
        assertArrayEquals(net.scores(x), MixedNet.load(file).scores(x), 0f)
    }
}
