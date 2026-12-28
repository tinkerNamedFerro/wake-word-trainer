package io.github.tinkernamedferro.wwt

import android.content.Context
import android.media.MediaRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Source(val id: Int, val title: String, val hint: String) {
    VOICE_RECOGNITION(MediaRecorder.AudioSource.VOICE_RECOGNITION, "Voice recognition", "Recommended: tuned for speech, no gain control"),
    UNPROCESSED(MediaRecorder.AudioSource.UNPROCESSED, "Unprocessed", "Rawest signal, quieter"),
    DEFAULT(MediaRecorder.AudioSource.MIC, "Default mic", "Normal app audio, may be processed"),
}

/**
 * Flashing from inside this app is on hold: models are exported and loaded with
 * the DSP loader's own app. Set true to bring back the Flash tab and its guide.
 */
const val FLASH_IN_APP = false

/** User choices, including the parts that differ between phones. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val word = MutableStateFlow(prefs.getString("wakeWord", DEFAULT_WORD) ?: DEFAULT_WORD)
    val wakeWord: StateFlow<String> = word

    fun setWakeWord(value: String) {
        val clean = value.trim().take(30)
        if (slug(clean).isEmpty()) return
        prefs.edit().putString("wakeWord", clean)
            .putStringSet("usedWords", usedWords().toSet() + clean + word.value).apply()
        word.value = clean
    }

    /** As they were typed, which their folder names are not. */
    fun usedWords(): List<String> = prefs.getStringSet("usedWords", emptySet()).orEmpty().sorted()

    var source: Source
        get() = Source.entries.firstOrNull { it.name == prefs.getString("source", null) } ?: Source.VOICE_RECOGNITION
        set(v) = prefs.edit().putString("source", v.name).apply()

    /** Largest model the phone's DSP accepts, converted. */
    var maxModelBytes: Int
        get() = prefs.getInt("maxModelBytes", 116_736)
        set(v) = prefs.edit().putInt("maxModelBytes", v).apply()

    /** The app that loads models onto the DSP. */
    var loaderPackage: String
        get() = prefs.getString("loaderPackage", "org.librewakeword") ?: "org.librewakeword"
        set(v) = prefs.edit().putString("loaderPackage", v.trim()).apply()

    /** Which version of the word marking the stored recordings have. */
    var marking: Int
        get() = prefs.getInt("marking", 1)
        set(v) = prefs.edit().putInt("marking", v).apply()

    /** The app a detection opens through [OpenAppActivity]; null for the default. */
    var openPackage: String?
        get() = prefs.getString("openPackage", null)
        set(v) = prefs.edit().putString("openPackage", v).apply()

    var useBackgroundPack: Boolean
        get() = prefs.getBoolean("backgroundPack", true)
        set(v) = prefs.edit().putBoolean("backgroundPack", v).apply()

    /** Folder name of the model last handed to the DSP loader, for this word. */
    fun loadedModel(word: String): String? = prefs.getString("loaded:${slug(word)}", null)

    fun setLoadedModel(word: String, name: String?) =
        prefs.edit().putString("loaded:${slug(word)}", name).apply()

    companion object {
        const val DEFAULT_WORD = "computer"

        /** Folder and file name for a wake word. */
        fun slug(word: String): String =
            word.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "_").trim('_')
    }
}
