package wwt.data

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What was said. */
@Serializable
enum class Kind(val positive: Boolean, private val template: String) {
    /** The wake word said the way it should wake the phone: what must fire. */
    WAKE(true, "%s (command voice)"),

    /** The word said casually: must not fire. */
    NORMAL(false, "%s (normal voice)"),

    /** The word inside an ordinary sentence: must not fire. */
    SENTENCE(false, "%s in a sentence"),

    /** Talking without the word. */
    SPEECH(false, "other speech"),

    /** Room noise, TV, music. */
    BACKGROUND(false, "background noise");

    /** Has single utterances to find, as opposed to a stretch of audio. */
    val utterances: Boolean get() = this == WAKE || this == NORMAL || this == SENTENCE

    fun title(word: String): String = template.format(word)
}

@Serializable
enum class Distance(val title: String) {
    NEAR("near (under 30 cm)"),
    ARM("arm's length"),
    ROOM("across the room"),
    FAR("another room"),
}

@Serializable
enum class Mode { SPAM, SNIPPET, LONG, TRIGGER, IMPORT }

/** Why the app kept a clip while listening. */
@Serializable
enum class Trigger {
    /** The detector fired. */
    DETECTED,

    /** The score came close but stayed under the cutoff. */
    NEAR_MISS,

    /** The user pressed "it missed me". */
    MISSED,
}

/** A stretch of speech inside a recording. */
@Serializable
data class Segment(val startMs: Int, val endMs: Int, val rejected: Boolean = false)

@Serializable
data class Recording(
    val id: String,
    val kind: Kind,
    val mode: Mode,
    val distance: Distance = Distance.ARM,
    val source: String = "",
    val durationMs: Int = 0,
    val createdAt: Long = 0,
    /** One entry per utterance; empty for noise and long speech. */
    val segments: List<Segment> = emptyList(),
    val trigger: Trigger? = null,
    /** False until a person confirmed [kind] of a trigger clip; unconfirmed clips are not trained on. */
    val reviewed: Boolean = true,
    /** A near miss followed by another attempt within a few seconds. */
    val repeated: Boolean = false,
    val score: Float = 0f,
    val device: String = "",
    val note: String = "",
) {
    val file: String get() = "audio/$id.wav"

    /** Utterances that count. */
    val goodSegments: List<Segment> get() = segments.filter { !it.rejected }
}

@Serializable
private data class Manifest(val version: Int = 1, val recordings: List<Recording> = emptyList())

/**
 * A folder of `manifest.json` plus `audio/<id>.wav`. All writers in one process
 * must share one instance.
 */
class Dataset(val dir: File) {
    private val manifest = File(dir, "manifest.json")
    private var cache: List<Recording>? = null

    @Synchronized
    fun all(): List<Recording> {
        cache?.let { return it }
        val loaded = if (manifest.exists()) {
            JSON.decodeFromString<Manifest>(manifest.readText()).recordings
        } else {
            emptyList()
        }
        cache = loaded
        return loaded
    }

    fun audio(r: Recording): File = File(dir, r.file)

    fun audioFile(id: String): File = File(dir, "audio/$id.wav")

    @Synchronized
    fun add(r: Recording) = save(all().filter { it.id != r.id } + r)

    @Synchronized
    fun update(id: String, change: (Recording) -> Recording) =
        save(all().map { if (it.id == id) change(it) else it })

    @Synchronized
    fun delete(id: String) {
        all().firstOrNull { it.id == id }?.let { audio(it).delete() }
        save(all().filter { it.id != id })
    }

    private fun save(recordings: List<Recording>) {
        dir.mkdirs()
        val tmp = File(dir, "manifest.json.tmp")
        tmp.writeText(JSON.encodeToString(Manifest.serializer(), Manifest(recordings = recordings)))
        check(tmp.renameTo(manifest)) { "could not replace manifest.json" }
        cache = recordings
    }

    /** Writes the whole dataset as a zip. */
    @Synchronized
    fun export(out: OutputStream) {
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(JSON.encodeToString(Manifest.serializer(), Manifest(recordings = all())).toByteArray())
            zip.closeEntry()
            for (r in all()) {
                val f = audio(r)
                if (!f.exists()) continue
                zip.putNextEntry(ZipEntry(r.file))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    /** Merges an exported zip into this dataset; returns the number of recordings added. */
    @Synchronized
    fun import(input: InputStream): Int {
        var incoming = emptyList<Recording>()
        val have = all().map { it.id }.toSet()
        val staged = File(dir, "import.tmp").apply { deleteRecursively(); mkdirs() }
        try {
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (e.name == "manifest.json") {
                        incoming = JSON.decodeFromString<Manifest>(zip.readBytes().decodeToString()).recordings
                    } else {
                        // only ever write plain audio/<id>.wav names, never a path from the zip
                        val id = AUDIO_ENTRY.matchEntire(e.name)?.groupValues?.get(1) ?: continue
                        File(staged, "$id.wav").outputStream().use { zip.copyTo(it) }
                    }
                }
            }
            val fresh = incoming.filter { it.id !in have && SAFE_ID.matches(it.id) && File(staged, "${it.id}.wav").exists() }
            File(dir, "audio").mkdirs()
            for (r in fresh) {
                check(File(staged, "${r.id}.wav").renameTo(audio(r))) { "could not store ${r.id}" }
            }
            save(all() + fresh)
            return fresh.size
        } finally {
            staged.deleteRecursively()
        }
    }

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
        val SAFE_ID = Regex("[A-Za-z0-9_-]+")
        val AUDIO_ENTRY = Regex("audio/([A-Za-z0-9_-]+)\\.wav")
    }
}
