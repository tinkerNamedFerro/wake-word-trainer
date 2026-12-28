package io.github.tinkernamedferro.wwt.ui

import android.content.Context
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
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.tinkernamedferro.wwt.App
import io.github.tinkernamedferro.wwt.Source

@Composable
fun SetupScreen() {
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

        Section("This phone") {
            Text("${Build.MANUFACTURER} ${Build.MODEL} · ${Build.SOC_MODEL} · Android ${Build.VERSION.RELEASE}")
            Text("Recording works on any phone with Android 12 or newer. Loading a model onto the DSP does not.")
        }
    }
}

fun installed(context: Context, packageName: String): Boolean =
    runCatching { context.packageManager.getPackageInfo(packageName, 0) }.isSuccess

@Composable
fun Check(ok: Boolean, title: String, detail: String) {
    Text("${if (ok) "✅" else "⬜"} $title\n$detail")
}
