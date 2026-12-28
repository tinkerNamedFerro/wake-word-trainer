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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.tinkernamedferro.wwt.App
import io.github.tinkernamedferro.wwt.Settings
import io.github.tinkernamedferro.wwt.audio.Player
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import wwt.data.Dataset
import wwt.data.Kind
import wwt.data.Recording

@Composable
fun DataScreen() {
    val context = LocalContext.current
    val app = App.of(context)
    val word by app.settings.wakeWord.collectAsStateWithLifecycle()
    val dataset = app.dataset(word)
    var version by remember { mutableIntStateOf(0) }
    val recordings = remember(word, version) { dataset.all().sortedByDescending { it.createdAt } }
    var open by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<Recording?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    fun io(done: String, work: () -> String?) {
        busy = true
        scope.launch {
            val message = withContext(Dispatchers.IO) {
                runCatching { work() ?: done }.getOrElse { "Failed: ${it.message}" }
            }
            busy = false
            version++
            toast(message)
        }
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            io("Exported") {
                context.contentResolver.openOutputStream(uri, "wt")!!.use { dataset.export(it) }
                null
            }
        }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            io("Imported") {
                val n = context.contentResolver.openInputStream(uri)!!.use { dataset.import(it) }
                "Imported $n recording(s)"
            }
        }
    }

    deleting?.let { r ->
        Confirm(
            title = "Delete this recording?",
            text = "${r.kind.title(word)}, ${duration(r.durationMs)}. It cannot be recovered.",
            confirm = "Delete",
            onConfirm = {
                dataset.delete(r.id)
                deleting = null
                version++
            },
            onDismiss = { deleting = null },
        )
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = Spacing),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Column(Modifier.padding(top = Spacing), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Summary(word, recordings)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy && recordings.isNotEmpty(), onClick = {
                        export.launch("wake-${Settings.slug(word)}.zip")
                    }) { Text("Export zip") }
                    OutlinedButton(enabled = !busy, onClick = { import.launch(arrayOf("application/zip")) }) {
                        Text("Import zip")
                    }
                }
            }
        }
        items(recordings, key = { it.id }) { r ->
            Row(r, word, dataset, open == r.id, { open = if (open == r.id) null else r.id }, { deleting = r }) {
                version++
            }
        }
    }
}

@Composable
private fun Summary(word: String, recordings: List<Recording>) {
    Section("Collected for “$word”") {
        for (kind in Kind.entries) {
            val of = recordings.filter { it.kind == kind && it.reviewed }
            val minutes = of.sumOf { it.durationMs } / 60_000.0
            if (kind.utterances) {
                val n = of.sumOf { it.goodSegments.size }
                val goal = if (kind == Kind.WAKE) 300 else 100
                Text("${kind.title(word)}: $n of $goal or more")
            } else {
                Text("${kind.title(word)}: %.0f of 15 minutes or more".format(minutes))
            }
        }
        Text(
            "Spread the command voice over every distance, and record on different days.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun Row(
    r: Recording,
    word: String,
    dataset: Dataset,
    open: Boolean,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onChanged: () -> Unit,
) {
    Card(onClick = onToggle, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(r.kind.title(word), style = MaterialTheme.typography.titleSmall)
            val count = if (r.kind.utterances) " · ${r.goodSegments.size} utterance(s)" else ""
            val whenMade = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(r.createdAt))
            Text(
                "$whenMade · ${duration(r.durationMs)} · ${r.distance.title}$count",
                style = MaterialTheme.typography.bodySmall,
            )
            if (open) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { Player.play(dataset.audio(r)) }) { Text("Play all") }
                    TextButton(onClick = onDelete) { Text("Delete") }
                }
                r.segments.forEachIndexed { i, s ->
                    Row {
                        TextButton(onClick = {
                            Player.play(dataset.audio(r), (s.startMs - 150).coerceAtLeast(0), s.endMs + 150)
                        }) { Text("▶ %d · %.1f s".format(i + 1, (s.endMs - s.startMs) / 1000.0)) }
                        TextButton(onClick = {
                            dataset.update(r.id) { rec ->
                                rec.copy(
                                    segments = rec.segments.mapIndexed { j, x ->
                                        if (j == i) x.copy(rejected = !x.rejected) else x
                                    },
                                )
                            }
                            onChanged()
                        }) { Text(if (s.rejected) "Ignored (tap to use)" else "Ignore") }
                    }
                }
            }
        }
    }
}
