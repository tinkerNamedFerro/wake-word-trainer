package io.github.tinkernamedferro.wwt.ui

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
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import io.github.tinkernamedferro.wwt.listen.ListenService
import io.github.tinkernamedferro.wwt.listen.ListenState
import io.github.tinkernamedferro.wwt.listen.TestKind
import io.github.tinkernamedferro.wwt.model.Model
import wwt.data.Kind
import wwt.data.Trigger

@Composable
fun TestScreen() {
    val context = LocalContext.current
    val app = App.of(context)
    val word by app.settings.wakeWord.collectAsStateWithLifecycle()
    val state by ListenService.listener.collectAsStateWithLifecycle()
    val withMic = rememberWithMic()
    val models = remember(word, state.listening) { Model.all(context, word) }
    var picked by rememberSaveable { mutableStateOf("") }
    var test by rememberSaveable { mutableStateOf(TestKind.PROMPTED) }
    var prompts by rememberSaveable { mutableIntStateOf(20) }
    val model = models.firstOrNull { it.name == picked } ?: models.firstOrNull()
    var cutoff by remember(model?.name) { mutableFloatStateOf(model?.cutoff ?: 0.9f) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Spacing),
        verticalArrangement = Arrangement.spacedBy(Spacing),
    ) {
        if (model == null) {
            Section("Nothing to test yet") { Text("Train or import a model on the Train tab.") }
            return@Column
        }
        if (state.listening) {
            Live(state, word)
        } else {
            Section("Test a model") {
                Choice(models.take(6), model, { it.title }) { picked = it.name }
                Choice(TestKind.entries, test, { it.title }) { test = it }
                Text(
                    when (test) {
                        TestKind.PROMPTED -> "The screen says when to say “$word”. Try each distance. Counts what it misses."
                        TestKind.NEGATIVE -> "Leave the TV on, talk, use the word casually. Counts false alarms per hour."
                        TestKind.FREE -> "Use it as you would. Every trigger is saved; near misses ask “was that you?”."
                    },
                )
                if (test == TestKind.PROMPTED) Choice(listOf(10, 20, 50), prompts, { "$it times" }) { prompts = it }
                Text("Cutoff %.2f (higher: fewer false alarms, more misses)".format(cutoff))
                Slider(value = cutoff, onValueChange = { cutoff = it }, valueRange = 0.1f..0.99f)
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { withMic { ListenService.start(context, model.name, test, cutoff, prompts) } },
                ) { Text("Start listening") }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }
        if (state.model.isNotEmpty()) Results(state, word)
    }
}

@Composable
private fun Live(state: ListenState, word: String) {
    val context = LocalContext.current
    Section {
        if (state.test == TestKind.PROMPTED) {
            Text(
                if (state.sayNow) "Say “$word”" else "Wait…",
                style = MaterialTheme.typography.displayMedium,
                color = if (state.sayNow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("${state.prompts} of ${state.promptsWanted}")
        } else {
            Text("Listening · ${duration(state.elapsedMs.toInt())}", style = MaterialTheme.typography.headlineSmall)
        }
        LinearProgressIndicator(progress = { state.score }, modifier = Modifier.fillMaxWidth().height(16.dp))
        Text("Score %.2f · fires at %.2f".format(state.score, state.cutoff))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { ListenService.stop(context) }) { Text("Stop") }
            if (state.test == TestKind.FREE) {
                OutlinedButton(onClick = { ListenService.missed(context) }) { Text("It missed me") }
            }
        }
    }
}

@Composable
private fun Results(state: ListenState, word: String) {
    val context = LocalContext.current
    val dataset = App.of(context).dataset(word)
    var version by remember { mutableIntStateOf(0) }
    Section("Results") {
        when (state.test) {
            TestKind.PROMPTED -> if (state.prompts > 0) {
                Text(
                    "Heard ${state.hits} of ${state.prompts} (%.0f%%)".format(100.0 * state.hits / state.prompts),
                    style = MaterialTheme.typography.titleLarge,
                )
            }
            TestKind.NEGATIVE -> {
                val hours = state.elapsedMs / 3_600_000.0
                Text(
                    "${state.detected} false alarm(s) in ${duration(state.elapsedMs.toInt())}" +
                        if (hours > 0.05) " · %.1f per hour".format(state.detected / hours) else "",
                    style = MaterialTheme.typography.titleLarge,
                )
            }
            TestKind.FREE -> Text("${state.detected} trigger(s), ${state.nearMisses} near miss(es)")
        }
        for (event in state.events) {
            val saved = remember(event.id, version, event.repeated) { dataset.all().firstOrNull { it.id == event.id } }
                ?: continue
            Column {
                Text(
                    "${triggerName(event.trigger)} · %.2f".format(event.score) +
                        (if (event.repeated) " · said again" else "") +
                        when {
                            !saved.reviewed -> ""
                            saved.kind == Kind.WAKE -> " · you"
                            else -> " · not the command"
                        },
                )
                Row {
                    TextButton(onClick = { Player.play(dataset.audio(saved), triggerName(event.trigger)) }) { Text("▶ Play") }
                    TextButton(onClick = {
                        dataset.update(saved.id) { it.copy(kind = Kind.WAKE, reviewed = true) }
                        version++
                    }) { Text("That was me") }
                    if (event.trigger != Trigger.MISSED) {
                        TextButton(onClick = {
                            dataset.update(saved.id) { it.copy(kind = Kind.SPEECH, reviewed = true) }
                            version++
                        }) { Text("Not me") }
                    }
                }
            }
        }
    }
}
