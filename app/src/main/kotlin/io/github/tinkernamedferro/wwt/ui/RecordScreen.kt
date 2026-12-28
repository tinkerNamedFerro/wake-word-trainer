package io.github.tinkernamedferro.wwt.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import io.github.tinkernamedferro.wwt.BuildConfig
import io.github.tinkernamedferro.wwt.audio.Player
import io.github.tinkernamedferro.wwt.record.Phase
import io.github.tinkernamedferro.wwt.record.RecordRequest
import io.github.tinkernamedferro.wwt.record.RecordService
import io.github.tinkernamedferro.wwt.record.RecorderState
import wwt.data.Distance
import wwt.data.Kind
import wwt.data.LineAdvance
import wwt.data.Mode
import wwt.data.Recording
import wwt.data.Script

private enum class Style(val title: String, val kinds: List<Kind>) {
    SPAM("Repeat the word", listOf(Kind.WAKE, Kind.NORMAL)),
    SNIPPET("One at a time", listOf(Kind.WAKE, Kind.NORMAL)),
    READ("Read aloud", listOf(Kind.SENTENCE, Kind.SPEECH)),
    NOISE("Background", listOf(Kind.BACKGROUND)),
}

/** Mic permission plus notifications (for the stop button), asked on first use. */
@Composable
fun rememberWithMic(): (() -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasMic(context)) pending?.invoke()
        pending = null
    }
    return { action ->
        val wanted = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            .filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (hasMic(context)) {
            action()
        } else {
            pending = action
            ask.launch(wanted.toTypedArray())
        }
    }
}

fun hasMic(context: Context) =
    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

@Composable
fun RecordScreen() {
    val context = LocalContext.current
    val app = App.of(context)
    val word by app.settings.wakeWord.collectAsStateWithLifecycle()
    val state by RecordService.recorder.collectAsStateWithLifecycle()
    val withMic = rememberWithMic()

    var style by rememberSaveable { mutableStateOf(Style.SPAM) }
    var picked by rememberSaveable { mutableStateOf(Kind.WAKE) }
    var distance by rememberSaveable { mutableStateOf(Distance.ARM) }
    var minutes by rememberSaveable { mutableIntStateOf(2) }
    var delay by rememberSaveable { mutableIntStateOf(3) }
    var autoStop by rememberSaveable { mutableStateOf(true) }
    var line by rememberSaveable { mutableIntStateOf(0) }
    val idle = state.phase == Phase.IDLE
    val chosen = if (picked in style.kinds) picked else style.kinds.first()

    fun request() = RecordRequest(
        kind = chosen,
        distance = distance,
        mode = when {
            style == Style.SNIPPET -> Mode.SNIPPET
            chosen == Kind.SPEECH || chosen == Kind.BACKGROUND -> Mode.LONG
            else -> Mode.SPAM
        },
        seconds = if (style == Style.SNIPPET) 0 else minutes * 60,
        delaySeconds = if (style == Style.SNIPPET) 0 else delay,
        stopAfterPause = style == Style.SNIPPET && autoStop,
    )

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(Spacing),
            verticalArrangement = Arrangement.spacedBy(Spacing),
        ) {
            if (idle) {
                Text(
                    "v${BuildConfig.VERSION_NAME} · built ${BuildConfig.BUILT_AT}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.saved?.let { Saved(it, word) }
                WordSwitch(word)
                Section {
                    Choice(Style.entries, style, { it.title }) { style = it }
                    if (style.kinds.size > 1) {
                        Choice(style.kinds, chosen, { it.title(word) }) { picked = it }
                    }
                    Text("Distance", style = MaterialTheme.typography.labelLarge)
                    Choice(Distance.entries, distance, { it.title }) { distance = it }
                    if (style != Style.SNIPPET) {
                        Text("Length", style = MaterialTheme.typography.labelLarge)
                        Choice(listOf(1, 2, 5, 10, 20), minutes, { "$it min" }) { minutes = it }
                        Text("Start delay (time to walk away)", style = MaterialTheme.typography.labelLarge)
                        Choice(listOf(0, 3, 10, 20), delay, { "${it}s" }) { delay = it }
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Switch(autoStop, { autoStop = it })
                            Text("Stop by itself after the pause")
                        }
                    }
                }
            } else {
                Live(state)
            }

            if (style == Style.READ) {
                Teleprompter(chosen, word, state, line) { line = it }
            } else {
                Section("What to do") { Text(instructions(style, chosen, word)) }
            }

            state.error?.let { Text("Could not record: $it", color = MaterialTheme.colorScheme.error) }
        }
        if (idle) {
            Button(
                modifier = Modifier.fillMaxWidth().padding(Spacing).height(72.dp),
                onClick = { withMic { RecordService.start(context, request()) } },
            ) { Text("Record", style = MaterialTheme.typography.titleLarge) }
        }
    }
}

/** Which word is being recorded. Each keeps its own recordings and models. */
@Composable
private fun WordSwitch(word: String) {
    val app = App.of(LocalContext.current)
    val words = remember { app.words() }
    Section("Wake word") {
        Choice((words + word).distinct(), word, { it }) { app.settings.setWakeWord(it) }
        Text("Add another on the Setup tab.", style = MaterialTheme.typography.bodySmall)
    }
}

/** One line at a time, in big letters; it moves on by itself after each pause. */
@Composable
private fun Teleprompter(kind: Kind, word: String, state: RecorderState, line: Int, onLine: (Int) -> Unit) {
    val lines = remember(kind, word) {
        if (kind == Kind.SENTENCE) Script.sentences(word) else Script.reading(word)
    }
    val recording = state.phase == Phase.RECORDING
    val advance = remember(recording, lines) { LineAdvance() }
    LaunchedEffect(state.elapsedMs, recording) {
        if (recording && advance.push(state.levelDb)) onLine(line + 1)
    }
    Section("Read this out") {
        Text(lines[line.mod(lines.size)], style = MaterialTheme.typography.headlineMedium)
        Text(
            "Then: " + lines[(line + 1).mod(lines.size)],
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { onLine(line - 1) }) { Text("Back") }
            Button(onClick = { onLine(line + 1) }) { Text("Next") }
            Text("${line.mod(lines.size) + 1} of ${lines.size}")
        }
        Text(
            "Tap Record and read in your everyday voice. The next line appears when you pause.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** What the last recording caught, with a chance to drop it straight away. */
@Composable
private fun Saved(saved: Recording, word: String) {
    val app = App.of(LocalContext.current)
    var removed by remember(saved.id) { mutableStateOf(app.dataset(word).all().none { it.id == saved.id }) }
    if (removed) return
    Section("Saved") {
        Text(
            if (saved.kind.utterances) {
                "${saved.segments.size} utterance(s) in ${duration(saved.durationMs)}"
            } else {
                "${duration(saved.durationMs)} of ${saved.kind.title(word)}"
            },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { Player.play(app.dataset(word).audio(saved), saved.kind.title(word)) }) { Text("Play") }
            OutlinedButton(onClick = {
                app.dataset(word).delete(saved.id)
                removed = true
            }) { Text("Delete it") }
        }
    }
}

private fun instructions(style: Style, kind: Kind, word: String): String = when {
    kind == Kind.BACKGROUND -> "Leave the room as it usually sounds: TV, music, cooking, typing. Don't say “$word”."
    style == Style.SPAM && kind == Kind.WAKE ->
        "Say “$word” the way you would command it, again and again. Leave about a second of quiet between each one."
    style == Style.SPAM -> "Say “$word” casually, as in conversation, with about a second of quiet between each one."
    kind == Kind.WAKE ->
        "Tap Record, wait one second, say “$word” the way you would command it, then stay quiet for a second."
    else -> "Tap Record, wait one second, say “$word” casually, then stay quiet for a second."
}

@Composable
private fun Live(state: RecorderState) {
    val context = LocalContext.current
    val request = state.request ?: return
    Section {
        when (state.phase) {
            Phase.COUNTDOWN -> Text("Starting in ${state.countdown}…", style = MaterialTheme.typography.displaySmall)
            Phase.SAVING -> Text("Saving…", style = MaterialTheme.typography.headlineSmall)
            else -> {
                val headline = when {
                    request.mode != Mode.SNIPPET -> duration(state.elapsedMs) +
                        if (request.seconds > 0) " / " + duration(request.seconds * 1000) else ""
                    state.elapsedMs < 800 -> "Wait…"
                    else -> "Speak now"
                }
                Text(headline, style = MaterialTheme.typography.displaySmall)
                LinearProgressIndicator(
                    progress = { ((state.levelDb + 70f) / 70f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(12.dp),
                )
                Text("Peak ${state.levelDb.toInt()} dBFS")
                if (request.kind.utterances && request.mode == Mode.SPAM) {
                    Text("Heard so far: ${state.utterances}", style = MaterialTheme.typography.titleLarge)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { RecordService.stop(context) }) { Text("Stop and save") }
            OutlinedButton(onClick = { RecordService.cancel(context) }) { Text("Discard") }
        }
    }
}
