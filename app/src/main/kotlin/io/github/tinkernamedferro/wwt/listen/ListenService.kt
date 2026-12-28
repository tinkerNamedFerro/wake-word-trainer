package io.github.tinkernamedferro.wwt.listen

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.VibratorManager
import io.github.tinkernamedferro.wwt.App
import io.github.tinkernamedferro.wwt.BuildConfig
import io.github.tinkernamedferro.wwt.R
import io.github.tinkernamedferro.wwt.audio.Mic
import io.github.tinkernamedferro.wwt.audio.Player
import io.github.tinkernamedferro.wwt.model.Model
import io.github.tinkernamedferro.wwt.ui.MainActivity
import java.io.File
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import wwt.audio.SAMPLE_RATE
import wwt.audio.Wav
import wwt.data.Kind
import wwt.data.Trigger
import wwt.detect.Detector
import wwt.detect.Heard

enum class TestKind(val title: String) {
    /** Listen and keep everything that triggers, to be reviewed. */
    FREE("Free listening"),

    /** The app asks for the command again and again and counts what it hears. */
    PROMPTED("Say it when asked"),

    /** Nothing said now is a command: every trigger is a false accept. */
    NEGATIVE("Don't say the command"),
}

data class Event(val id: String, val trigger: Trigger, val score: Float, val at: Long, val repeated: Boolean = false)

data class ListenState(
    val listening: Boolean = false,
    val test: TestKind = TestKind.FREE,
    val model: String = "",
    val cutoff: Float = 0.9f,
    val score: Float = 0f,
    val elapsedMs: Long = 0,
    val detected: Int = 0,
    val nearMisses: Int = 0,
    /** Prompted test: how many prompts have been judged, and how many were heard. */
    val prompts: Int = 0,
    val hits: Int = 0,
    val promptsWanted: Int = 0,
    /** Prompted test: true while the command is expected. */
    val sayNow: Boolean = false,
    val events: List<Event> = emptyList(),
    val error: String? = null,
)

class ListenService : Service() {
    @Volatile
    private var stopRequested = false

    @Volatile
    private var missedRequested = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopRequested = true
            ACTION_MISSED -> missedRequested = true
            ACTION_START -> start(intent)
        }
        if (worker == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        if (worker != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            state.value = ListenState(error = "Microphone permission is missing")
            return
        }
        val app = App.of(this)
        val word = app.settings.wakeWord.value
        val name = intent.getStringExtra("model")
        val model = Model.all(this, word).firstOrNull { it.name == name }
        if (model == null) {
            state.value = ListenState(error = "That model no longer exists")
            return
        }
        val test = TestKind.valueOf(intent.getStringExtra("test")!!)
        val cutoff = intent.getFloatExtra("cutoff", model.cutoff)
        val prompts = if (test == TestKind.PROMPTED) intent.getIntExtra("prompts", 20) else 0
        // debug builds can be fed a file instead of the microphone, to test on an emulator
        val file = if (BuildConfig.DEBUG) intent.getStringExtra("audio")?.let(::File) else null

        startForeground(NOTIFICATION, ongoing(word), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        Player.stop()
        stopRequested = false
        missedRequested = false
        state.value = ListenState(
            listening = true, test = test, model = model.name, cutoff = cutoff, promptsWanted = prompts,
        )
        worker = thread(name = "listener") {
            val wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wwt:listen")
            wake.acquire(4 * 60 * 60 * 1000L)
            try {
                DspModel(model.tflite).use { listen(it, model, word, test, cutoff, prompts, file) }
                state.update { it.copy(listening = false, sayNow = false) }
            } catch (e: Exception) {
                state.update { it.copy(listening = false, error = e.message ?: e.javaClass.simpleName) }
            } finally {
                wake.release()
                worker = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun listen(
        dsp: DspModel,
        model: Model,
        word: String,
        test: TestKind,
        cutoff: Float,
        prompts: Int,
        file: File?,
    ) {
        val app = App.of(this)
        val dataset = app.dataset(word)
        val source = app.settings.source
        val detector = Detector(cutoff, smoothing = model.smoothing)
        val ring = Ring()
        val chunk = ShortArray(SAMPLE_RATE / 10)
        val fromFile = file?.let { Wav.read(it) }
        val mic = if (fromFile == null) Mic(this, source) else null

        var samples = 0L
        var lastNearMiss: Event? = null
        // a clip waits half a second so the end of the word is in it
        var pending: Triple<Trigger, Float, Long>? = null
        var promptOpenAt = if (prompts > 0) PROMPT_LEAD_MS else Long.MAX_VALUE
        var promptHeard = false

        fun now() = samples / (SAMPLE_RATE / 1000)

        fun keep(trigger: Trigger, score: Float) {
            val kind = if (test == TestKind.NEGATIVE) Kind.SPEECH else Kind.WAKE
            // what the test itself established needs no review
            val reviewed = test == TestKind.NEGATIVE || (test == TestKind.PROMPTED && trigger != Trigger.NEAR_MISS)
            val saved = Clips.save(dataset, ring.snapshot(), trigger, kind, reviewed, score, source.name)
            val event = Event(saved.id, trigger, score, System.currentTimeMillis())

            // a second go right after a near miss means the first one was most likely real
            val before = lastNearMiss
            if (trigger != Trigger.MISSED && before != null && Detector.isRepeat(before.at, event.at)) {
                dataset.update(before.id) { it.copy(repeated = true) }
                state.update { s ->
                    s.copy(events = s.events.map { if (it.id == before.id) it.copy(repeated = true) else it })
                }
                if (!reviewed && test == TestKind.FREE) ask(word, before.id, repeated = true)
                lastNearMiss = null
            }
            if (trigger == Trigger.NEAR_MISS) {
                lastNearMiss = event
                if (test == TestKind.FREE) ask(word, saved.id, repeated = false)
            }
            state.update {
                it.copy(
                    detected = it.detected + if (trigger == Trigger.DETECTED) 1 else 0,
                    nearMisses = it.nearMisses + if (trigger == Trigger.NEAR_MISS) 1 else 0,
                    events = (listOf(event) + it.events).take(30),
                )
            }
        }

        try {
            while (!stopRequested) {
                val n = if (mic != null) {
                    mic.read(chunk)
                } else {
                    val left = (fromFile!!.size - samples).coerceAtMost(chunk.size.toLong()).toInt()
                    if (left <= 0) break
                    fromFile.copyInto(chunk, 0, samples.toInt(), samples.toInt() + left)
                    Thread.sleep(100)
                    left
                }
                if (n == 0) continue
                ring.write(chunk, n)
                samples += n
                var best = 0f
                dsp.process(chunk, n) { p ->
                    when (val heard = detector.push(p)) {
                        is Heard.Detected -> {
                            if (now() >= promptOpenAt) promptHeard = true
                            pending = Triple(Trigger.DETECTED, heard.score, now() + 500)
                            buzz()
                        }
                        is Heard.NearMiss -> pending = Triple(Trigger.NEAR_MISS, heard.score, now() + 100)
                        null -> {}
                    }
                    best = maxOf(best, detector.score)
                }
                pending?.let { (trigger, score, due) ->
                    if (now() >= due) {
                        pending = null
                        keep(trigger, score)
                    }
                }
                if (missedRequested) {
                    missedRequested = false
                    keep(Trigger.MISSED, detector.score)
                }

                // the prompted test: "say it now" for a few seconds, then judge
                if (prompts > 0 && now() >= promptOpenAt + PROMPT_OPEN_MS) {
                    if (promptHeard) {
                        state.update { it.copy(hits = it.hits + 1) }
                    } else {
                        keep(Trigger.MISSED, best)
                    }
                    state.update { it.copy(prompts = it.prompts + 1) }
                    promptHeard = false
                    promptOpenAt = now() + PROMPT_GAP_MS
                    if (state.value.prompts >= prompts) break
                }
                val sayNow = prompts > 0 && now() >= promptOpenAt
                state.update { it.copy(score = best, elapsedMs = now(), sayNow = sayNow) }
            }
            pending?.let { (trigger, score, _) -> keep(trigger, score) }
        } finally {
            mic?.close()
        }
    }

    private fun buzz() {
        // short, and after the word, so it does not disturb what is being recorded
        getSystemService(VibratorManager::class.java).defaultVibrator
            .vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun ask(word: String, id: String, repeated: Boolean) {
        fun action(name: String, title: String, code: Int): Notification.Action {
            val intent = Intent(this, ReviewReceiver::class.java)
                .setAction(name)
                .putExtra(ReviewReceiver.EXTRA_ID, id)
                .putExtra(ReviewReceiver.EXTRA_WORD, word)
            val pending = PendingIntent.getBroadcast(
                this, id.hashCode() + code, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Action.Builder(null, title, pending).build()
        }
        val notification = Notification.Builder(this, App.CHANNEL_ASK)
            .setSmallIcon(R.drawable.icon)
            .setContentTitle(if (repeated) "You said it twice. Was the first one you?" else "Almost heard “$word”")
            .setContentText("Tap to teach the next model.")
            .addAction(action(ReviewReceiver.ACTION_ME, "That was me", 0))
            .addAction(action(ReviewReceiver.ACTION_NOT_ME, "Not me", 1))
            .setOnlyAlertOnce(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(id, ReviewReceiver.ASK_NOTIFICATION, notification)
    }

    private fun ongoing(word: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 2, Intent(this, ListenService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, App.CHANNEL_WORK)
            .setSmallIcon(R.drawable.icon)
            .setContentTitle("Listening for “$word”")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION = 3
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val ACTION_MISSED = "missed"
        private const val PROMPT_LEAD_MS = 4000L
        private const val PROMPT_OPEN_MS = 2500L
        private const val PROMPT_GAP_MS = 2500L

        private val state = MutableStateFlow(ListenState())
        val listener: StateFlow<ListenState> = state

        fun start(context: Context, model: String, test: TestKind, cutoff: Float, prompts: Int = 20) {
            context.startForegroundService(
                Intent(context, ListenService::class.java)
                    .setAction(ACTION_START)
                    .putExtra("model", model)
                    .putExtra("test", test.name)
                    .putExtra("cutoff", cutoff)
                    .putExtra("prompts", prompts),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ListenService::class.java).setAction(ACTION_STOP))
        }

        fun missed(context: Context) {
            context.startService(Intent(context, ListenService::class.java).setAction(ACTION_MISSED))
        }
    }
}
