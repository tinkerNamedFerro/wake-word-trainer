package io.github.tinkernamedferro.wwt.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.tinkernamedferro.wwt.App
import io.github.tinkernamedferro.wwt.dsp.Loader
import io.github.tinkernamedferro.wwt.model.Model
import io.github.tinkernamedferro.wwt.train.TrainService
import java.io.File
import wwt.data.Kind
import wwt.train.Trainer

private enum class Effort(val title: String, val steps: Int) {
    QUICK("Quick (a few minutes)", 800),
    NORMAL("Normal", 2000),
    THOROUGH("Thorough", 5000),
}

@Composable
fun TrainScreen() {
    val context = LocalContext.current
    val app = App.of(context)
    val word by app.settings.wakeWord.collectAsStateWithLifecycle()
    val state by TrainService.training.collectAsStateWithLifecycle()
    var effort by rememberSaveable { mutableStateOf(Effort.NORMAL) }
    var pack by remember { mutableStateOf(app.settings.useBackgroundPack) }
    var version by remember { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf<Model?>(null) }
    var exported by remember { mutableStateOf<List<String>?>(null) }

    val recordings = remember(word, version, state.finished) { app.dataset(word).all().filter { it.reviewed } }
    val models = remember(word, version, state.finished) { Model.all(context, word) }
    val packFiles = remember { context.assets.list("background").orEmpty().count { it.endsWith(".ulaw") } }
    val commands = recordings.filter { it.kind == Kind.WAKE }.sumOf { it.goodSegments.size }
    val casual = recordings.filter { it.kind == Kind.NORMAL }.sumOf { it.goodSegments.size }
    val otherMinutes = recordings.filter { !it.kind.positive && it.kind != Kind.NORMAL }.sumOf { it.durationMs } / 60_000.0

    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val message = runCatching {
            val bytes = uris.map { context.contentResolver.openInputStream(it)!!.use { s -> s.readBytes() } }
            val tflite = bytes.singleOrNull { it.size > 8 && String(it, 4, 4) == "TFL3" }
            val json = bytes.singleOrNull { it.firstOrNull { b -> !b.toInt().toChar().isWhitespace() } == '{'.code.toByte() }
            require(tflite != null && json != null) { "pick one .tflite and its .json together" }
            Model.import(context, word, tflite, json.decodeToString())
            "Model imported"
        }.getOrElse { "Failed: ${it.message}" }
        version++
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    exported?.let { names -> Exported(names) { exported = null } }

    deleting?.let { model ->
        Confirm(
            title = "Delete this model?",
            text = "${model.title}. A copy already loaded on the DSP keeps running there.",
            confirm = "Delete",
            onConfirm = {
                model.dir.deleteRecursively()
                deleting = null
                version++
            },
            onDismiss = { deleting = null },
        )
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Spacing),
        verticalArrangement = Arrangement.spacedBy(Spacing),
    ) {
        Section("Train on this phone") {
            Text("$commands command utterances · $casual casual · %.0f min of other audio".format(otherMinutes))
            if (commands < Trainer.MIN_COMMANDS) {
                Text("Record at least ${Trainer.MIN_COMMANDS} command utterances first; 300 or more works much better.")
            }
            if (packFiles > 0) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Switch(pack, {
                        pack = it
                        app.settings.useBackgroundPack = it
                    }, enabled = !state.running)
                    Text("Add built-in background noise and other voices")
                }
            } else {
                Text("This build has no background pack (tools/fetch_backgrounds.py adds it).")
            }
            Choice(Effort.entries, effort, { it.title }, enabled = !state.running) { effort = it }
            if (state.running) {
                Text("${state.stage}" + (state.loss?.let { " · loss %.4f".format(it) } ?: ""))
                LinearProgressIndicator(progress = { state.fraction }, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = { TrainService.cancel(context) }) { Text("Cancel") }
                Text("You can leave the app. Keeping the phone on a charger helps.", style = MaterialTheme.typography.bodySmall)
            } else {
                Button(
                    enabled = commands >= Trainer.MIN_COMMANDS,
                    onClick = { TrainService.start(context, effort.steps) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Train a new model") }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }

        for (model in models) {
            Section(model.title) {
                ModelSummary(model, word)
                Button(
                    onClick = {
                        runCatching {
                            require(!Model.exporter(context).unsafeForDsp(model.tflite.readBytes())) {
                                "this model was made by an older version and would false-trigger on the DSP; train again"
                            }
                            Loader.saveToDownloads(context, model, word)
                        }.onSuccess { exported = it }
                            .onFailure {
                                Toast.makeText(context, "Export failed: ${it.message}", Toast.LENGTH_LONG).show()
                            }
                    },
                ) { Text("Export for LibreWakeWord") }
                TextButton(onClick = { deleting = model }) { Text("Delete") }
            }
        }

        Section("Model made on a computer") {
            Text("Export the data (Data tab), train with the wwt tool or microWakeWord, then pick its .tflite and .json together.")
            OutlinedButton(onClick = { import.launch(arrayOf("*/*")) }) { Text("Import a model") }
        }
    }
}

/** Both file names and the steps: the loader needs the two files picked together. */
@Composable
private fun Exported(names: List<String>, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Two files saved") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("In the folder " + names.first().substringBeforeLast('/'), style = MaterialTheme.typography.titleSmall)
                names.forEach { Text(it.substringAfterLast('/'), style = MaterialTheme.typography.bodySmall) }
                Text("In LibreWakeWord: Settings, then “Add microWakeWord model”.")
                Text("Pick both: press and hold the first file, tap the second, then tap Select or Open.")
                Text("A single tap picks one file and the import fails.")
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
    )
}

@Composable
fun ModelSummary(model: Model, word: String) {
    val summary = model.summary
    if (summary != null) {
        val r = summary.report
        Text(
            "On audio it did not learn from: heard %.0f%% of %d commands".format(r.chosen.recall * 100, r.heldCommands) +
                (if (r.heldCasual > 0) ", fired on %.0f%% of %d casual “$word”".format(r.chosen.casualRate * 100, r.heldCasual) else "") +
                ", %.1f false accepts per hour (%.0f min checked).".format(r.chosen.falsePerHour, r.heldNegativeMinutes),
        )
        summary.warnings.forEach { Text("⚠ $it", style = MaterialTheme.typography.bodySmall) }
    } else {
        Text("Imported; test it to see how well it does.")
    }
    Text(
        "Cutoff %.2f · %d KB".format(model.cutoff, model.tflite.length() / 1024),
        style = MaterialTheme.typography.bodySmall,
    )
    val tests = File(model.dir, "tests.txt")
    if (tests.exists()) tests.readLines().takeLast(5).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
}
