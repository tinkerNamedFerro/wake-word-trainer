package wwt.cli

import java.io.File
import java.util.zip.ZipFile
import kotlin.system.exitProcess
import wwt.audio.SAMPLE_RATE
import wwt.data.Dataset
import wwt.data.Kind
import wwt.model.MixedNet
import wwt.model.Spec
import wwt.train.AugmentOptions
import wwt.train.BackgroundPack

import wwt.train.Exporter
import wwt.train.Features
import wwt.train.Stretch
import wwt.train.TrainOptions
import wwt.train.Trainer

private const val USAGE = """
usage:
  wwt train  --data <export.zip|folder> --out <dir> [--word computer] [--steps 6000]
             [--negatives <audio dir>]... [--max-negative-minutes 120] [--assets <dir>]
             [--feature-negatives <file>]... [--fooled-by <file>]...
  wwt scores --model <weights.wwm> --wav <file>      probabilities, one per 30 ms

The default background pack (tools/fetch_backgrounds.py) is used when present.
--negatives takes any folder of audio (audiobooks, podcasts, TV) as extra
"not the command" sound; ffmpeg decodes it. --feature-negatives takes the same as
saved features (little-endian uint16, 40 a frame), for many hours of it, and
--fooled-by takes features that set off an earlier model, to be seen more often. It must not contain the wake command.
"""

private val AUDIO = setOf("wav", "mp3", "m4a", "m4b", "flac", "ogg", "opus", "aac")

fun main(args: Array<String>) {
    val options = HashMap<String, MutableList<String>>()
    var i = 1
    while (i + 1 < args.size) {
        options.getOrPut(args[i].removePrefix("--")) { mutableListOf() }.add(args[i + 1])
        i += 2
    }
    fun one(name: String) = options[name]?.last()
    fun need(name: String) = one(name) ?: fail("missing --$name")

    when (args.firstOrNull()) {
        "train" -> train(
            data = File(need("data")),
            out = File(need("out")),
            word = one("word") ?: "computer",
            steps = one("steps")?.toInt() ?: 6000,
            negatives = options["negatives"].orEmpty().map(::File),
            maxNegativeMinutes = one("max-negative-minutes")?.toInt() ?: 120,
            featureNegatives = options["feature-negatives"].orEmpty().map(::File),
            fooledBy = options["fooled-by"].orEmpty().map(::File),
            assets = File(one("assets") ?: "app/src/main/assets"),
        )
        "scores" -> {
            val net = MixedNet.load(File(need("model")))
            val audio = wwt.audio.Wav.read(File(need("wav")))
            val skip = one("skip-frames")?.toInt() ?: 0
            val features = Features.of(audio).all()
            println(net.scores(features.copyOfRange(skip * Spec.FEATURES, features.size)).joinToString("\n"))
        }
        else -> fail("unknown command")
    }
}

private fun fail(why: String): Nothing {
    System.err.println("$why\n$USAGE")
    exitProcess(2)
}

private fun train(
    data: File,
    out: File,
    word: String,
    steps: Int,
    negatives: List<File>,
    maxNegativeMinutes: Int,
    featureNegatives: List<File>,
    fooledBy: List<File>,
    assets: File,
) {
    val template = File(assets, "template.tflite")
    if (!template.isFile) fail("no template at $template (run from the repository root or pass --assets)")
    val exporter = Exporter.of(template.readBytes(), File(assets, "patchmap.json").readText())

    var temporary: File? = null
    val dataset = if (data.isDirectory) {
        Dataset(data)
    } else {
        ZipFile(data).close() // fail early on something that is not a zip
        val dir = kotlin.io.path.createTempDirectory("wwt-data").toFile()
        temporary = dir
        Dataset(dir).also { set -> data.inputStream().use { set.import(it) } }
    }
    try {
        val extra = BackgroundPack.load(File(assets, "background")) + decode(negatives, maxNegativeMinutes)
            .map { Stretch(it, Kind.SPEECH, "extra") }
        var last = ""
        val summary = Trainer.run(
            dataset = dataset,
            wakeWord = word,
            out = out,
            exporter = exporter,
            options = TrainOptions(
                steps = steps,
                augment = AugmentOptions(positiveCopies = 40, maxPositives = 20_000),
            ),
            extra = extra,
            extraFeatures = featureNegatives.map(Features::read),
            hardFeatures = fooledBy.map(Features::read),
        ) {
            val line = "%s %3.0f%%%s".format(it.stage, it.fraction * 100, it.loss?.let { l -> "  loss %.4f".format(l) } ?: "")
            if (it.stage != last || (it.fraction * 100).toInt() % 5 == 0) println(line)
            last = it.stage
        }
        val r = summary.report
        println()
        println("cutoff %.2f: heard %.0f%% of %d held-out commands, fired on %.0f%% of %d casual ones,".format(
            r.chosen.cutoff, r.chosen.recall * 100, r.heldCommands, r.chosen.casualRate * 100, r.heldCasual))
        println("%.2f false accepts per hour over %.1f minutes of other audio".format(
            r.chosen.falsePerHour, r.heldNegativeMinutes))
        summary.warnings.forEach { println("note: $it") }
        println("wrote ${File(out, "model.tflite")} (${summary.tfliteBytes} bytes) and model.json")
    } finally {
        temporary?.deleteRecursively()
    }
}

/** Every audio file under [dirs] as 16 kHz mono, up to [maxMinutes] in total. */
private fun decode(dirs: List<File>, maxMinutes: Int): List<ShortArray> {
    var left = maxMinutes * 60L * SAMPLE_RATE
    val out = ArrayList<ShortArray>()
    val files = dirs.flatMap { d ->
        require(d.exists()) { "$d does not exist" }
        d.walk().filter { it.isFile && it.extension.lowercase() in AUDIO }.sorted().toList()
    }.shuffled(java.util.Random(1))
    for (f in files) {
        if (left <= 0) break
        // at most ten minutes from one file, so many voices are heard
        val process = ProcessBuilder(
            "ffmpeg", "-nostdin", "-v", "error", "-i", f.absolutePath,
            "-t", "600", "-ac", "1", "-ar", "$SAMPLE_RATE", "-f", "s16le", "-",
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val bytes = process.inputStream.readBytes()
        process.waitFor()
        val samples = ShortArray(minOf((bytes.size / 2).toLong(), left).toInt())
        java.nio.ByteBuffer.wrap(bytes, 0, samples.size * 2)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        if (samples.isEmpty()) continue
        left -= samples.size
        out.add(samples)
    }
    if (dirs.isNotEmpty()) println("extra negatives: ${out.size} files, ${maxMinutes - left / 60 / SAMPLE_RATE} minutes")
    return out
}

