package io.github.tinkernamedferro.wwt.model

import android.content.Context
import io.github.tinkernamedferro.wwt.App
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import wwt.train.Exporter
import wwt.train.Manifest
import wwt.train.TrainSummary

/** A model folder: model.tflite + model.json, and summary.json if trained on this phone. */
class Model(val dir: File) {
    val name: String get() = dir.name
    val tflite: File get() = File(dir, "model.tflite")
    val json: File get() = File(dir, "model.json")

    val manifest: Manifest? by lazy { runCatching { Manifest.parse(json.readText()) }.getOrNull() }
    val summary: TrainSummary? by lazy { runCatching { TrainSummary.read(File(dir, "summary.json")) }.getOrNull() }
    val cutoff: Float get() = manifest?.micro?.probabilityCutoff ?: 0.9f
    val smoothing: Int get() = manifest?.micro?.slidingWindowSize ?: 5

    val title: String
        get() {
            val kind = if (name.endsWith(IMPORTED)) "imported" else "trained here"
            val stamp = runCatching { STAMP.parse(name.take(15)) }.getOrNull()
            val date = stamp?.let { SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(it) } ?: name
            return "$date · $kind"
        }

    companion object {
        private const val IMPORTED = "-imported"
        private val STAMP = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

        private fun root(context: Context, word: String) = File(App.of(context).wordDir(word), "models")

        /** Newest first. */
        fun all(context: Context, word: String): List<Model> =
            root(context, word).listFiles().orEmpty()
                .map { Model(it) }
                .filter { it.tflite.isFile && it.json.isFile }
                .sortedByDescending { it.name }

        fun newDir(context: Context, word: String, imported: Boolean = false): File =
            File(root(context, word), STAMP.format(Date()) + if (imported) IMPORTED else "")

        /** Takes a model made elsewhere (the PC trainer, microWakeWord). */
        fun import(context: Context, word: String, tflite: ByteArray, manifestJson: String): Model {
            require(tflite.size > 8 && String(tflite, 4, 4) == "TFL3") { "the model is not a .tflite file" }
            val manifest = Manifest.parse(manifestJson)
            val dir = newDir(context, word, imported = true)
            dir.mkdirs()
            File(dir, "model.tflite").writeBytes(tflite)
            File(dir, "model.json").writeText(manifest.copy(model = "model.tflite").toJson())
            return Model(dir)
        }

        fun exporter(context: Context): Exporter = Exporter.of(
            context.assets.open("template.tflite").use { it.readBytes() },
            context.assets.open("patchmap.json").use { it.readBytes().decodeToString() },
        )
    }
}
