package io.github.tinkernamedferro.wwt.record

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.VibratorManager
import io.github.tinkernamedferro.wwt.App
import io.github.tinkernamedferro.wwt.R
import io.github.tinkernamedferro.wwt.audio.Mic
import io.github.tinkernamedferro.wwt.audio.Player
import io.github.tinkernamedferro.wwt.ui.MainActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import wwt.audio.SAMPLE_RATE
import wwt.audio.Segmenter
import wwt.audio.Wav
import wwt.data.Distance
import wwt.data.Kind
import wwt.data.Mode
import wwt.data.Recording

data class RecordRequest(
    val kind: Kind,
    val distance: Distance,
    val mode: Mode,
    /** Stop by itself after this long; 0 means until the user stops it. */
    val seconds: Int = 0,
    val delaySeconds: Int = 0,
    /** Stop once something was said and the room has been quiet again. */
    val stopAfterPause: Boolean = false,
)

enum class Phase { IDLE, COUNTDOWN, RECORDING, SAVING }

data class RecorderState(
    val phase: Phase = Phase.IDLE,
    val request: RecordRequest? = null,
    val countdown: Int = 0,
    val elapsedMs: Int = 0,
    val levelDb: Float = -90f,
    val utterances: Int = 0,
    /** The last finished recording. */
    val saved: Recording? = null,
    val error: String? = null,
)

/** Records in the foreground, so it keeps going with the screen off and the phone across the room. */
class RecordService : Service() {
    @Volatile
    private var stopRequested = false

    @Volatile
    private var cancelled = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopRequested = true
            ACTION_CANCEL -> {
                cancelled = true
                stopRequested = true
            }
            ACTION_START -> start(intent)
        }
        if (worker == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        if (worker != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            state.update { RecorderState(error = "Microphone permission is missing") }
            return
        }
        val request = RecordRequest(
            kind = Kind.valueOf(intent.getStringExtra("kind")!!),
            distance = Distance.valueOf(intent.getStringExtra("distance")!!),
            mode = Mode.valueOf(intent.getStringExtra("mode")!!),
            seconds = intent.getIntExtra("seconds", 0),
            delaySeconds = intent.getIntExtra("delay", 0),
            stopAfterPause = intent.getBooleanExtra("stopAfterPause", false),
        )
        startForeground(NOTIFICATION, notification("Recording"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        Player.stop()
        stopRequested = false
        cancelled = false
        state.value = RecorderState(Phase.COUNTDOWN, request, request.delaySeconds)
        worker = thread(name = "recorder") {
            val wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wwt:record")
            wake.acquire((MAX_SECONDS + request.delaySeconds + 60) * 1000L)
            try {
                record(request)
            } catch (e: Exception) {
                state.value = RecorderState(error = e.message ?: e.javaClass.simpleName)
            } finally {
                wake.release()
                worker = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun record(request: RecordRequest) {
        for (left in request.delaySeconds downTo 1) {
            state.update { it.copy(countdown = left) }
            repeat(10) {
                if (stopRequested) {
                    state.value = RecorderState()
                    return
                }
                Thread.sleep(100)
            }
        }
        val app = App.of(this)
        val word = app.settings.wakeWord.value
        val dataset = app.dataset(word)
        val source = app.settings.source
        val now = System.currentTimeMillis()
        val id = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date(now)) + "-" + request.kind.name.lowercase()
        val file = dataset.audioFile(id)
        state.update { it.copy(phase = Phase.RECORDING) }

        val limit = (if (request.seconds > 0) request.seconds else MAX_SECONDS).coerceAtMost(MAX_SECONDS) * SAMPLE_RATE
        var heard = ShortArray(SAMPLE_RATE * 30)
        var total = 0
        val chunk = ShortArray(SAMPLE_RATE / 10)
        var floorDb = 0f
        var loud = false
        var quietMs = 0
        var sinceCount = 0

        Mic(this, source).use { mic ->
            Wav.Writer(file).use { wav ->
                while (!stopRequested && total < limit) {
                    val n = mic.read(chunk)
                    if (n == 0) continue
                    wav.write(chunk, n)
                    if (total + n > heard.size) heard = heard.copyOf(maxOf(heard.size * 2, total + n))
                    chunk.copyInto(heard, total, 0, n)
                    total += n
                    val level = Segmenter.peakDb(chunk, 0, n)
                    val elapsed = total / (SAMPLE_RATE / 1000)

                    if (request.stopAfterPause) {
                        // learn the room for half a second, then wait for a word and the quiet after it
                        if (elapsed <= 500) {
                            floorDb = if (elapsed <= 100) level else minOf(floorDb, level)
                        } else if (level > floorDb + 15f) {
                            loud = true
                            quietMs = 0
                        } else if (loud) {
                            quietMs += 100
                            if (quietMs >= PAUSE_MS) stopRequested = true
                        }
                        if (elapsed >= SNIPPET_MAX_MS) stopRequested = true
                    }

                    sinceCount += n
                    if (request.kind.utterances && sinceCount >= SAMPLE_RATE * 3) {
                        sinceCount = 0
                        wav.flush()
                        val found = mark(request.kind, heard.copyOf(total)).size
                        state.update { it.copy(utterances = found) }
                    }
                    state.update { it.copy(elapsedMs = elapsed, levelDb = level) }
                }
            }
        }

        if (cancelled) {
            file.delete()
            state.value = RecorderState()
            return
        }
        state.update { it.copy(phase = Phase.SAVING) }
        val segments = if (request.kind.utterances) mark(request.kind, heard.copyOf(total)) else emptyList()
        val recording = Recording(
            id = id,
            kind = request.kind,
            mode = request.mode,
            distance = request.distance,
            source = source.name,
            durationMs = total / (SAMPLE_RATE / 1000),
            createdAt = now,
            segments = segments,
            device = "${Build.MANUFACTURER} ${Build.MODEL}",
        )
        dataset.add(recording)
        state.value = RecorderState(saved = recording, request = request, utterances = segments.size)
        if (request.seconds > 0) buzz()
    }

    private fun mark(kind: Kind, audio: ShortArray) =
        if (kind.words) Segmenter.words(audio) else Segmenter.segments(audio)

    private fun buzz() {
        getSystemService(VibratorManager::class.java).defaultVibrator
            .vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 200, 300), -1))
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RecordService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, App.CHANNEL_WORK)
            .setSmallIcon(R.drawable.icon)
            .setContentTitle(text)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop and save", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION = 1
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val ACTION_CANCEL = "cancel"
        const val MAX_SECONDS = 30 * 60
        private const val PAUSE_MS = 1200
        private const val SNIPPET_MAX_MS = 15_000

        private val state = MutableStateFlow(RecorderState())
        val recorder: StateFlow<RecorderState> = state

        fun start(context: Context, r: RecordRequest) {
            context.startForegroundService(
                Intent(context, RecordService::class.java)
                    .setAction(ACTION_START)
                    .putExtra("kind", r.kind.name)
                    .putExtra("distance", r.distance.name)
                    .putExtra("mode", r.mode.name)
                    .putExtra("seconds", r.seconds)
                    .putExtra("delay", r.delaySeconds)
                    .putExtra("stopAfterPause", r.stopAfterPause),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RecordService::class.java).setAction(ACTION_STOP))
        }

        fun cancel(context: Context) {
            context.startService(Intent(context, RecordService::class.java).setAction(ACTION_CANCEL))
        }
    }
}
