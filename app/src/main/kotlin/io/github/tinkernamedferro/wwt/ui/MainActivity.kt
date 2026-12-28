package io.github.tinkernamedferro.wwt.ui

import android.media.AudioManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.tinkernamedferro.wwt.FLASH_IN_APP
import io.github.tinkernamedferro.wwt.listen.ListenService
import io.github.tinkernamedferro.wwt.record.Phase
import io.github.tinkernamedferro.wwt.record.RecordService

private enum class Screen(val title: String) {
    RECORD("Record"), DATA("Data"), TRAIN("Train"), TEST("Test"), DSP("Flash to DSP"), SETUP("Setup")
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // the volume buttons set playback volume even while nothing is playing
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Root() }
            }
        }
    }

    @Composable
    private fun Root() {
        var tab by rememberSaveable { mutableIntStateOf(0) }
        val recorder by RecordService.recorder.collectAsStateWithLifecycle()
        val listener by ListenService.listener.collectAsStateWithLifecycle()
        val busy = recorder.phase != Phase.IDLE || listener.listening
        LaunchedEffect(busy) {
            if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        Column(Modifier.safeDrawingPadding()) {
            val shown = Screen.entries.filter { FLASH_IN_APP || it != Screen.DSP }
            ScrollableTabRow(selectedTabIndex = shown.indexOf(Screen.entries[tab]), edgePadding = Spacing) {
                shown.forEach { s ->
                    Tab(selected = tab == s.ordinal, onClick = { tab = s.ordinal }, text = { Text(s.title) })
                }
            }
            Box(Modifier.weight(1f)) {
                when (Screen.entries[tab]) {
                    Screen.RECORD -> RecordScreen()
                    Screen.DATA -> DataScreen()
                    Screen.TRAIN -> TrainScreen()
                    Screen.TEST -> TestScreen()
                    Screen.DSP -> DspScreen()
                    Screen.SETUP -> SetupScreen(openDsp = { tab = Screen.DSP.ordinal })
                }
            }
            PlayerBar()
        }
    }
}
