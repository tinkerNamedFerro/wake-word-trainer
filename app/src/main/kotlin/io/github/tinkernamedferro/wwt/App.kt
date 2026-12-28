package io.github.tinkernamedferro.wwt

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import java.io.File
import kotlin.concurrent.thread
import wwt.data.Dataset

class App : Application() {
    lateinit var settings: Settings
        private set

    private val datasets = HashMap<String, Dataset>()

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_WORK, "Recording and listening", NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_UPDATES, "App updates", NotificationManager.IMPORTANCE_DEFAULT),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ASK, "Was that you?", NotificationManager.IMPORTANCE_HIGH).apply {
                // the phone's own sounds must not end up in the recording
                setSound(null, null)
                enableVibration(false)
            },
        )
        remarkOnce()
    }

    /** After an update that marks words better, marks the existing recordings again, once. */
    private fun remarkOnce() {
        if (settings.marking >= MARKING) return
        thread {
            val words = File(getExternalFilesDir(null) ?: filesDir, "words").list().orEmpty()
            runCatching { words.forEach { dataset(it).remark() } }.onSuccess { settings.marking = MARKING }
        }
    }

    /** Recordings are kept per wake word, so switching words never mixes them. */
    @Synchronized
    fun dataset(word: String = settings.wakeWord.value): Dataset =
        datasets.getOrPut(Settings.slug(word)) { Dataset(File(wordDir(word), "dataset")) }

    /** Words to offer, the current one first: used before, or suggested. */
    fun words(): List<String> {
        val used = settings.usedWords() + File(getExternalFilesDir(null) ?: filesDir, "words").list().orEmpty().sorted()
        return (listOf(settings.wakeWord.value) + used + SUGGESTED).distinctBy(Settings::slug)
    }

    /** On external app storage so `adb pull` can reach it from a computer. */
    fun wordDir(word: String = settings.wakeWord.value): File =
        File(getExternalFilesDir(null) ?: filesDir, "words/${Settings.slug(word)}")

    companion object {
        private const val MARKING = 4
        private val SUGGESTED = listOf("computer", "marco")
        const val CHANNEL_WORK = "work"
        const val CHANNEL_ASK = "ask"
        const val CHANNEL_UPDATES = "updates"

        fun of(context: Context): App = context.applicationContext as App
    }
}
