package io.github.tinkernamedferro.wwt.ui

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.tinkernamedferro.wwt.App
import io.github.tinkernamedferro.wwt.dsp.Loader
import io.github.tinkernamedferro.wwt.model.Model

/**
 * Puts a model on the DSP through the loader app. Nothing here runs without a
 * tap on the confirm button, and the loader asks again before it does anything.
 */
@Composable
fun DspScreen() {
    val context = LocalContext.current
    val app = App.of(context)
    val word by app.settings.wakeWord.collectAsStateWithLifecycle()
    var resumed by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumed++
        onPauseOrDispose {}
    }
    val models = remember(word, resumed) { Model.all(context, word) }
    val drive = remember(resumed) { Loader.canDrive(context) }
    var picked by rememberSaveable { mutableStateOf("") }
    val model = models.firstOrNull { it.name == picked } ?: models.firstOrNull()
    var confirmLoad by remember { mutableStateOf(false) }
    var confirmRestore by remember { mutableStateOf(false) }
    var result by rememberSaveable { mutableStateOf<String?>(null) }
    var sending by rememberSaveable { mutableStateOf<String?>(null) }
    var loaded by remember(word, resumed) { mutableStateOf(app.settings.loadedModel(word)) }

    val load = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        result = if (r.resultCode == Activity.RESULT_OK) {
            app.settings.setLoadedModel(word, sending)
            loaded = sending
            (r.data?.getStringExtra("message") ?: "Accepted by the loader.") +
                "\nIts notification says whether the DSP took it."
        } else {
            r.data?.getStringExtra("error")?.let { "The loader refused: $it" } ?: "Cancelled; nothing changed."
        }
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        result = if (r.resultCode == Activity.RESULT_OK) {
            app.settings.setLoadedModel(word, null)
            loaded = null
            r.data?.getStringExtra("message") ?: "Stock assistant restored."
        } else {
            r.data?.getStringExtra("error")?.let { "Could not restore: $it" } ?: "Cancelled; nothing changed."
        }
    }

    val (supported, support) = Loader.deviceSupport()

    if (confirmLoad && model != null) {
        Confirm(
            title = "Flash this model to the DSP?",
            text = "${model.title}\n\nIt replaces what the phone listens for: “Hey Google” stops until you restore it. " +
                "A reboot also goes back to stock. $support",
            confirm = "Flash",
            onConfirm = {
                confirmLoad = false
                sending = model.name
                runCatching { load.launch(Loader.loadIntent(context, model)) }
                    .onFailure { result = "Could not open the loader: ${it.message}" }
            },
            onDismiss = { confirmLoad = false },
        )
    }
    if (confirmRestore) {
        Confirm(
            title = "Go back to stock?",
            text = "The custom model stops listening and “Hey Google” is restored.",
            confirm = "Restore",
            onConfirm = {
                confirmRestore = false
                runCatching { restore.launch(Loader.restoreIntent(context)) }
                    .onFailure { result = "Could not open the loader: ${it.message}" }
            },
            onDismiss = { confirmRestore = false },
        )
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Spacing),
        verticalArrangement = Arrangement.spacedBy(Spacing),
    ) {
        Section("Before you flash") {
            Check(supported, "This phone", support)
            Check(drive, "Model loader", if (drive) "Installed" else "Not installed, or too old. See the Setup tab.")
            Text("The loader needs Shizuku running; the Setup tab checks it.", style = MaterialTheme.typography.bodySmall)
        }

        if (model == null) {
            Section { Text("Train or import a model first.") }
        } else {
            Section("Choose a model") {
                Choice(models.take(8), model, { it.title + if (it.name == loaded) " · on the DSP" else "" }) {
                    picked = it.name
                }
                ModelSummary(model, word)
                val tested = java.io.File(model.dir, "tests.txt").exists()
                if (!tested) Text("⚠ Not tested yet. Try it on the Test tab first.")
                // the loader adds 4 bytes and may rebuild the file, so this is a first check only
                if (model.tflite.length() + 4 > app.settings.maxModelBytes) {
                    Text("⚠ Larger than this DSP accepts (${app.settings.maxModelBytes} bytes).")
                }
                Button(enabled = drive, onClick = { confirmLoad = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Flash to DSP")
                }
                if (!drive) {
                    OutlinedButton(onClick = {
                        val message = runCatching {
                            val names = Loader.saveToDownloads(context, model, word)
                            "Saved ${names.joinToString(" and ")} to Download. In the loader, import them as a microWakeWord model."
                        }.getOrElse { "Failed: ${it.message}" }
                        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                        result = message
                    }) { Text("Save the files to Download instead") }
                }
            }
        }

        Section("Roll back") {
            Text("To return to an earlier model of yours, choose it above and flash it again. A reboot always returns to stock.")
            OutlinedButton(enabled = drive, onClick = { confirmRestore = true }) { Text("Restore stock (Hey Google)") }
        }

        result?.let { Section("Last result") { Text(it) } }
    }
}
