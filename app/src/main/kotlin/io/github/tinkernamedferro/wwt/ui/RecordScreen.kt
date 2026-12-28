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
import io.github.tinkernamedferro.wwt.audio.Player
import io.github.tinkernamedferro.wwt.record.Phase
import io.github.tinkernamedferro.wwt.record.RecordRequest
import io.github.tinkernamedferro.wwt.record.RecordService
import io.github.tinkernamedferro.wwt.record.RecorderState
import wwt.data.Distance
import wwt.data.Kind
import wwt.data.Mode
import wwt.data.Recording

private enum class Style(val title: String) {
    SPAM("Timed, repeat"),
    SNIPPET("One at a time"),
    NEGATIVE("Not the word"),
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

private fun sentences(word: String) = listOf(
    "I need to restart my $word before the meeting.",
    "She left her $word on the kitchen table.",
    "My old $word takes forever to start up.",
    "Is the $word in the study still switched on?",
    "He fixes a $word or two on the weekend.",
    "We could ask the $word club about it tomorrow.",
)

@Composable
fun RecordScreen() {
    val context = LocalContext.current
    val app = App.of(context)
    val word by app.settings.wakeWord.collectAsStateWithLifecycle()
    val state by RecordService.recorder.collectAsStateWithLifecycle()
    val withMic = rememberWithMic()

    var style by rememberSaveable { mutableStateOf(Style.SPAM) }
    var kind by rememberSaveable { mutableStateOf(Kind.WAKE) }
    var negative by rememberSaveable { mutableStateOf(Kind.SPEECH) }
    var distance by rememberSaveable { mutableStateOf(Distance.ARM) }
    var minutes by rememberSaveable { mutableIntStateOf(2) }
    var delay by rememberSaveable { mutableIntStateOf(3) }
    var autoStop by rememberSaveable { mutableStateOf(true) }
    var sentence by rememberSaveable { mutableIntStateOf(0) }
    val idle = state.phase == Phase.IDLE
    val chosen = if (style == Style.NEGATIVE) negative else kind

    fun request() = RecordRequest(
        kind = chosen,
        distance = distance,
        mode = when {
            style == Style.SNIPPET -> Mode.SNIPPET
            chosen.utterances -> Mode.SPAM
            else -> Mode.LONG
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
                state.saved?.let { Saved(it, word) }
                Section {
                    Choice(Style.entries, style, { it.title }) { style = it }
                    if (style == Style.NEGATIVE) {
                        Choice(listOf(Kind.SPEECH, Kind.BACKGROUND), negative, { it.title(word) }) { negative = it }
                    } else {
                        Choice(listOf(Kind.WAKE, Kind.NORMAL, Kind.SENTENCE), kind, { it.title(word) }) { kind = it }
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

            Section("What to do") {
                Text(instructions(style, chosen, word))
                if (chosen == Kind.SENTENCE) {
                    val list = sentences(word)
                    Text("“${list[sentence % list.size]}”", style = MaterialTheme.typography.headlineSmall)
                    OutlinedButton(onClick = { sentence++ }) { Text("Another sentence") }
                }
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
            OutlinedButton(onClick = { Player.play(app.dataset(word).audio(saved)) }) { Text("Play") }
            OutlinedButton(onClick = {
                app.dataset(word).delete(saved.id)
                removed = true
            }) { Text("Delete it") }
        }
    }
}

private fun instructions(style: Style, kind: Kind, word: String): String = when {
    kind == Kind.SPEECH -> "Talk normally, read something, have a conversation. Never say “$word”."
    kind == Kind.BACKGROUND -> "Leave the room as it usually sounds: TV, music, cooking, typing. Don't say “$word”."
    kind == Kind.SENTENCE -> "Read the sentence in your everyday voice, straight through, without pausing around the word."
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
