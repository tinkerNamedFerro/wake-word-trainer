package wwt.train

import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.random.Random
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import wwt.data.Dataset
import wwt.model.Backprop
import wwt.model.MixedNet
import wwt.model.Parallel

data class TrainOptions(
    val steps: Int = 3000,
    val batchSize: Int = 64,
    val learningRate: Float = 0.002f,
    val targetFalsePerHour: Float = 0.5f,
    val augment: AugmentOptions = AugmentOptions(),
    val threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 16),
    val seed: Int = 1,
)

data class TrainProgress(val stage: String, val fraction: Float, val loss: Float? = null)

/** What a finished run leaves in its folder, next to model.tflite and model.json. */
@Serializable
data class TrainSummary(
    val wakeWord: String,
    val createdAt: Long,
    val steps: Int,
    val loss: Float,
    val commands: Int,
    val casual: Int,
    val negativeMinutes: Float,
    val tfliteBytes: Int,
    val report: Report,
    /** Why the numbers may not mean much yet. */
    val warnings: List<String>,
) {
    fun toJson(): String = JSON.encodeToString(serializer(), this)

    companion object {
        private val JSON = Json { encodeDefaults = true; prettyPrint = true; ignoreUnknownKeys = true }

        fun read(file: File): TrainSummary = JSON.decodeFromString(serializer(), file.readText())
    }
}

/** Dataset in, a DSP-shaped model and an honest report out. Runs on a phone or a PC. */
object Trainer {
    const val MIN_COMMANDS = 10

    fun run(
        dataset: Dataset,
        wakeWord: String,
        out: File,
        exporter: Exporter,
        options: TrainOptions = TrainOptions(),
        extra: List<Stretch> = emptyList(),
        extraFeatures: List<Features> = emptyList(),
        hardFeatures: List<Features> = emptyList(),
        cancelled: () -> Boolean = { false },
        progress: (TrainProgress) -> Unit = {},
    ): TrainSummary {
        progress(TrainProgress("Reading recordings", 0f))
        val split = Split.of(dataset, extra = extra)
        val commands = split.positives.size + split.heldPositives.size
        require(commands >= MIN_COMMANDS) { "record at least $MIN_COMMANDS command utterances first (have $commands)" }
        require(split.stretches.isNotEmpty() || split.hardNegatives.isNotEmpty()) {
            "record some audio that is not the command first, or add the background pack"
        }

        fun checkCancelled() {
            if (cancelled()) throw InterruptedException("training cancelled")
        }

        val corpus = Corpus(split, options.augment, extraFeatures, hardFeatures) {
            checkCancelled()
            progress(TrainProgress("Preparing audio", it))
        }
        val net = MixedNet(options.seed)
        val rng = Random(options.seed)
        var loss = 0f
        Parallel(options.threads).use { parallel ->
            val backprop = Backprop(net, parallel)
            var recent = 0f
            for (step in 0 until options.steps) {
                checkCancelled()
                // warm up, then follow half a cosine down to a tenth
                val warm = (step + 1) / 100f
                val decay = 0.1f + 0.45f * (1 + cos(PI * step / options.steps).toFloat())
                val l = backprop.train(corpus.batch(options.batchSize, rng), options.learningRate * minOf(1f, warm) * decay)
                check(!l.isNaN()) { "training diverged" }
                recent = if (step == 0) l else recent * 0.95f + l * 0.05f
                if (step % 10 == 0) progress(TrainProgress("Training", step / options.steps.toFloat(), recent))
            }
            loss = recent
            backprop.calibrateNorm(corpus.batch(512, rng))

            progress(TrainProgress("Building the DSP model", 0f))
            val calibration = corpus.batch(400, rng).map { it.features }
            val tflite = exporter.export(net, calibration)

            progress(TrainProgress("Testing on held-out audio", 0f))
            val report = Evaluator.run(split, { net.scores(it.all()) }, parallel, options.targetFalsePerHour)

            val warnings = buildList {
                if (commands < 200) add("Only $commands command utterances; aim for 300 or more.")
                if (report.heldCasual == 0) add("No casual “$wakeWord” recordings, so intonation is not tested.")
                if (report.heldNegativeMinutes < 10) {
                    add("Only %.1f minutes of held-out other audio; false accepts per hour is a rough guess."
                        .format(report.heldNegativeMinutes))
                }
            }
            val summary = TrainSummary(
                wakeWord = wakeWord,
                createdAt = System.currentTimeMillis(),
                steps = options.steps,
                loss = loss,
                commands = commands,
                casual = split.hardNegatives.size + split.heldHardNegatives.size,
                negativeMinutes = (split.stretches + split.heldStretches).sumOf { it.audio.size.toLong() } / 960_000f,
                tfliteBytes = tflite.size,
                report = report,
                warnings = warnings,
            )
            out.mkdirs()
            net.save(File(out, "weights.wwm"))
            File(out, "model.tflite").writeBytes(tflite)
            File(out, "model.json").writeText(
                Manifest(
                    wakeWord = wakeWord,
                    model = "model.tflite",
                    micro = MicroSettings(probabilityCutoff = report.chosen.cutoff),
                ).toJson(),
            )
            File(out, "summary.json").writeText(summary.toJson())
            return summary
        }
    }
}
