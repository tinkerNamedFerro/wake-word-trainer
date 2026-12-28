package io.github.tinkernamedferro.wwt

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import java.io.File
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
    }

    /** Recordings are kept per wake word, so switching words never mixes them. */
    @Synchronized
    fun dataset(word: String = settings.wakeWord.value): Dataset =
        datasets.getOrPut(Settings.slug(word)) { Dataset(File(wordDir(word), "dataset")) }

    /** On external app storage so `adb pull` can reach it from a computer. */
    fun wordDir(word: String = settings.wakeWord.value): File =
        File(getExternalFilesDir(null) ?: filesDir, "words/${Settings.slug(word)}")

    companion object {
        const val CHANNEL_WORK = "work"

        fun of(context: Context): App = context.applicationContext as App
    }
}
