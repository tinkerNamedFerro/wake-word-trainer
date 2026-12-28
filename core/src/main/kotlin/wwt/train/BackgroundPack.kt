package wwt.train

import java.io.File
import wwt.audio.MuLaw
import wwt.data.Kind

/**
 * The default "not the command" audio: `noise_*.ulaw` (rooms, streets) and
 * `speech_*.ulaw` (other people talking). See tools/fetch_backgrounds.py.
 */
object BackgroundPack {
    fun stretch(name: String, bytes: ByteArray): Stretch? {
        if (!name.endsWith(".ulaw")) return null
        val kind = if (name.startsWith("noise_")) Kind.BACKGROUND else Kind.SPEECH
        return Stretch(MuLaw.decode(bytes), kind, name, copies = 1)
    }

    fun load(dir: File): List<Stretch> =
        dir.listFiles().orEmpty().sortedBy { it.name }.mapNotNull { stretch(it.name, it.readBytes()) }
}
