package io.github.tinkernamedferro.wwt.ui

import android.media.AudioManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.tinkernamedferro.wwt.audio.Player
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Controls for whatever is playing, at the bottom of every screen. */
@Composable
fun PlayerBar() {
    val playback by Player.playback.collectAsStateWithLifecycle()
    val now = playback ?: return
    LaunchedEffect(now.playing) {
        while (now.playing) {
            Player.tick()
            delay(50)
        }
    }
    val audio = LocalContext.current.getSystemService(AudioManager::class.java)
    val loudest = remember { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }
    var volume by remember { mutableIntStateOf(audio.getStreamVolume(AudioManager.STREAM_MUSIC)) }
    // the phone's volume buttons move the slider too
    LaunchedEffect(Unit) {
        while (true) {
            volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            delay(300)
        }
    }
    Surface(tonalElevation = 6.dp) {
        Column(Modifier.fillMaxWidth().padding(horizontal = Spacing, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(now.title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = { Player.stop() }) { Text("Close") }
            }
            Slider(
                value = now.positionMs.toFloat(),
                onValueChange = { Player.seek(it.toInt()) },
                valueRange = 0f..now.durationMs.coerceAtLeast(1).toFloat(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(onClick = { Player.toggle() }) { Text(if (now.playing) "❚❚ Pause" else "▶ Play") }
                Text(
                    "%.1f / %.1f s".format(now.positionMs / 1000.0, now.durationMs / 1000.0),
                    modifier = Modifier.padding(start = Spacing),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (volume == 0) "Muted" else "Volume", modifier = Modifier.padding(end = Spacing))
                Slider(
                    value = volume.toFloat(),
                    onValueChange = {
                        volume = it.roundToInt()
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
                    },
                    valueRange = 0f..loudest.toFloat(),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
