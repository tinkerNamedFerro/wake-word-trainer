package io.github.tinkernamedferro.wwt.ui

import android.content.Intent
import android.os.Build
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.tinkernamedferro.wwt.App
import io.github.tinkernamedferro.wwt.FLASH_IN_APP
import io.github.tinkernamedferro.wwt.OpenAppActivity
import io.github.tinkernamedferro.wwt.R
import io.github.tinkernamedferro.wwt.Source
import io.github.tinkernamedferro.wwt.VERSION
import io.github.tinkernamedferro.wwt.dsp.Loader
import rikka.shizuku.Shizuku

@Composable
fun SetupScreen(openDsp: () -> Unit) {
    val context = LocalContext.current
    val app = App.of(context)
    val word by app.settings.wakeWord.collectAsStateWithLifecycle()
    var entry by remember(word) { mutableStateOf(word) }
    var source by remember { mutableStateOf(app.settings.source) }
    var resumed by remember { mutableIntStateOf(0) }
    val withMic = rememberWithMic()
    LifecycleResumeEffect(Unit) {
        resumed++
        onPauseOrDispose {}
    }
    val mic = remember(resumed) { hasMic(context) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Spacing),
        verticalArrangement = Arrangement.spacedBy(Spacing),
    ) {
        Section("Wake word") {
            OutlinedTextField(
                value = entry,
                onValueChange = { entry = it },
                label = { Text("The word you will train") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(enabled = entry.trim() != word, onClick = { app.settings.setWakeWord(entry) }) {
                Text("Use this word")
            }
            Text("Each word keeps its own recordings and models. “computer” is the default.")
        }

        Section("Recording") {
            Check(mic, "Microphone permission", "Needed to record and to test")
            if (!mic) OutlinedButton(onClick = { withMic { resumed++ } }) { Text("Allow") }
            Text("Microphone source")
            Choice(Source.entries, source, { it.title }) {
                source = it
                app.settings.source = it
            }
            Text(source.hint + ". The built-in microphone is used even with a headset connected.")
            OutlinedButton(onClick = {
                context.startActivity(
                    Intent(ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
                )
            }) { Text("App permissions") }
        }

        OpenApp(resumed)

        Section("About") {
            Text("Version $VERSION")
            Text("Newest change: " + stringResource(R.string.whats_new))
        }

        Section("This phone") {
            Text("${Build.MANUFACTURER} ${Build.MODEL} · ${Build.SOC_MODEL} · Android ${Build.VERSION.RELEASE}")
            Text("Recording, training and testing work on any phone with Android 12 or newer. The DSP does not.")
        }

        if (FLASH_IN_APP) {
            DspGuide(resumed, openDsp)
        } else {
            Section("Running a model on the DSP") {
                Text(
                    "Loading is done by the LibreWakeWord app. On the Train tab, export a model to Download. " +
                        "Then in LibreWakeWord's settings tap “Add microWakeWord model” and pick both files: press and hold the first, then tap the second.",
                )
            }
        }
    }
}

/** Which app a detection opens, for wake word apps that cannot pick it themselves. */
@Composable
private fun OpenApp(resumed: Int) {
    val context = LocalContext.current
    val app = App.of(context)
    var chosen by remember(resumed) { mutableStateOf(OpenAppActivity.chosen(context)) }
    var picking by remember { mutableStateOf(false) }
    val pm = context.packageManager
    fun label(name: String) = runCatching {
        pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString()
    }.getOrDefault(name)

    Section("When the wake word is heard") {
        Text("Opens: " + (chosen?.let(::label) ?: "nothing chosen"))
        OutlinedButton(onClick = { picking = true }) { Text("Choose an app") }
        Text(
            "In LibreWakeWord: Integrations, then under “Open an app” pick “Duet / app chosen in Wake Word Trainer”.",
            style = MaterialTheme.typography.bodySmall,
        )
    }

    if (picking) {
        val apps = remember {
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.activityInfo.packageName }
                .distinct()
                .filter { it != context.packageName }
                .map { it to label(it) }
                .sortedBy { it.second.lowercase() }
        }
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text("Open which app?") },
            text = {
                LazyColumn {
                    items(apps) { (name, title) ->
                        TextButton(onClick = {
                            app.settings.openPackage = name
                            chosen = name
                            picking = false
                        }, modifier = Modifier.fillMaxWidth()) { Text(title) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } },
        )
    }
}

/** The steps to run your own model on the phone's low-power DSP, each checked. */
@Composable
private fun DspGuide(resumed: Int, openDsp: () -> Unit) {
    val context = LocalContext.current
    val app = App.of(context)
    var loader by remember { mutableStateOf(app.settings.loaderPackage) }
    var maxBytes by remember { mutableStateOf(app.settings.maxModelBytes.toString()) }
    val (supported, support) = Loader.deviceSupport()
    val shizuku = remember(resumed) { Loader.installed(context, Loader.SHIZUKU) }
    val running = remember(resumed) { runCatching { Shizuku.pingBinder() }.getOrDefault(false) }
    val drive = remember(resumed, loader) { Loader.canDrive(context) }

    fun open(url: String) {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    }

    Section("Running a model on the DSP (optional)") {
        Text("This uses no root and flashes no firmware: a reboot returns the phone to stock.")

        Check(supported, "1. A supported phone", support)

        Check(
            shizuku,
            "2. Shizuku installed",
            "It lets the loader use the permissions of a computer's debugging shell.",
        )
        if (!shizuku) OutlinedButton(onClick = { open("https://shizuku.rikka.app/download/") }) { Text("Get Shizuku") }

        Check(
            running,
            "3. Shizuku running",
            "In Shizuku, use “Start via Wireless debugging” (Developer options must be on). " +
                "It has to be started again after each reboot.",
        )
        if (shizuku) {
            OutlinedButton(onClick = {
                context.packageManager.getLaunchIntentForPackage(Loader.SHIZUKU)?.let(context::startActivity)
            }) { Text("Open Shizuku") }
        }

        Check(
            drive,
            "4. Model loader installed",
            "A LibreWakeWord fork that accepts models from this app. It asks Shizuku for access itself; allow it there.",
        )
        if (!drive) OutlinedButton(onClick = { open("https://github.com/w1b/LibreWakeWord") }) { Text("About LibreWakeWord") }
        if (drive) {
            OutlinedButton(onClick = {
                context.packageManager.getLaunchIntentForPackage(app.settings.loaderPackage)?.let(context::startActivity)
            }) { Text("Open the loader") }
        }

        Text("5. Record, train and test a model, then flash it.")
        OutlinedButton(onClick = openDsp) { Text("Go to Flash to DSP") }
    }

    Section("Different phone or loader?") {
        OutlinedTextField(
            value = loader,
            onValueChange = {
                loader = it
                app.settings.loaderPackage = it
            },
            label = { Text("Loader app package") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = maxBytes,
            onValueChange = { text ->
                maxBytes = text.filter(Char::isDigit)
                maxBytes.toIntOrNull()?.let { app.settings.maxModelBytes = it }
            },
            label = { Text("Largest model the DSP takes (bytes)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text("116736 was measured on a Pixel 8a.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun Check(ok: Boolean, title: String, detail: String) {
    Text("${if (ok) "✅" else "⬜"} $title\n$detail")
}
