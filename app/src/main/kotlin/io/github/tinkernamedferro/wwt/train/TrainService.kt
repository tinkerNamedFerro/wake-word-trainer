package io.github.tinkernamedferro.wwt.train

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import io.github.tinkernamedferro.wwt.App
import io.github.tinkernamedferro.wwt.R
import io.github.tinkernamedferro.wwt.model.Model
import io.github.tinkernamedferro.wwt.ui.MainActivity
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import wwt.train.AugmentOptions
import wwt.train.BackgroundPack
import wwt.train.Stretch
import wwt.train.TrainOptions
import wwt.train.Trainer

data class TrainState(
    val running: Boolean = false,
    val stage: String = "",
    val fraction: Float = 0f,
    val loss: Float? = null,
    /** Folder of the model the last run made. */
    val finished: String? = null,
    val error: String? = null,
)

/** Training takes minutes, so it runs in the foreground and survives leaving the app. */
class TrainService : Service() {
    @Volatile
    private var cancel = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> cancel = true
            ACTION_START -> start(intent.getIntExtra("steps", 2000))
        }
        if (worker == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun start(steps: Int) {
        if (worker != null) return
        startForeground(NOTIFICATION, notification("Training", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        cancel = false
        state.value = TrainState(running = true, stage = "Starting")
        val app = App.of(this)
        val word = app.settings.wakeWord.value
        worker = thread(name = "trainer") {
            val wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wwt:train")
            wake.acquire(2 * 60 * 60 * 1000L)
            try {
                val dir = Model.newDir(this, word)
                var shown = -1
                Trainer.run(
                    dataset = app.dataset(word),
                    wakeWord = word,
                    out = dir,
                    exporter = Model.exporter(this),
                    options = TrainOptions(
                        steps = steps,
                        augment = AugmentOptions(maxPositives = 6000),
                        // leave a core for the rest of the phone
                        threads = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 8),
                    ),
                    extra = if (app.settings.useBackgroundPack) backgroundPack() else emptyList(),
                    cancelled = { cancel },
                ) { p ->
                    state.value = TrainState(running = true, stage = p.stage, fraction = p.fraction, loss = p.loss)
                    val percent = (p.fraction * 100).toInt()
                    if (percent != shown) {
                        shown = percent
                        getSystemService(NotificationManager::class.java)
                            .notify(NOTIFICATION, notification(p.stage, percent))
                    }
                }
                state.value = TrainState(finished = dir.name)
            } catch (e: InterruptedException) {
                state.value = TrainState()
            } catch (e: OutOfMemoryError) {
                state.value = TrainState(error = "Not enough memory. Turn off the background pack or train on a computer.")
            } catch (e: Exception) {
                state.value = TrainState(error = e.message ?: e.javaClass.simpleName)
            } finally {
                wake.release()
                worker = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun backgroundPack(): List<Stretch> =
        assets.list("background").orEmpty().sorted().filter { it.endsWith(".ulaw") }.mapNotNull { name ->
            BackgroundPack.stretch(name, assets.open("background/$name").use { it.readBytes() })
        }

    /** The system allows only so many background hours; give up cleanly. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        cancel = true
    }

    private fun notification(text: String, percent: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, App.CHANNEL_WORK)
            .setSmallIcon(R.drawable.icon)
            .setContentTitle(text)
            .setContentIntent(open)
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION = 2
        private const val ACTION_START = "start"
        private const val ACTION_CANCEL = "cancel"

        private val state = MutableStateFlow(TrainState())
        val training: StateFlow<TrainState> = state

        fun start(context: Context, steps: Int) {
            context.startForegroundService(
                Intent(context, TrainService::class.java).setAction(ACTION_START).putExtra("steps", steps),
            )
        }

        fun cancel(context: Context) {
            context.startService(Intent(context, TrainService::class.java).setAction(ACTION_CANCEL))
        }
    }
}
