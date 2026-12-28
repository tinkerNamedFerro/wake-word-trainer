package wwt.data

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import wwt.audio.SAMPLE_RATE
import wwt.audio.Segmenter
import wwt.audio.Wav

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

    /** Recordings of the word on its own, where each segment is one saying of it. */
    val words: Boolean get() = this == WAKE || this == NORMAL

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
private data class DspClip(
    val id: String,
    val time: Long = 0,
    val outcome: String = "",
    val label: String? = null,
    @kotlinx.serialization.SerialName("repeated_after_reject") val repeatedAfterReject: Boolean = false,
)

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

    /**
     * Finds the words again in repeat and imported recordings, for when the
     * marking has improved. Recordings with anything ignored by hand are left
     * alone. Returns the number changed.
     */
    fun remark(): Int {
        var changed = 0
        for (r in all()) {
            val repeated = r.mode == Mode.SPAM || r.mode == Mode.IMPORT
            if (!r.kind.words || !repeated || r.segments.any { it.rejected } || !audio(r).exists()) continue
            val found = Segmenter.words(Wav.read(audio(r)))
            if (found != r.segments) {
                update(r.id) { it.copy(segments = found) }
                changed++
            }
        }
        return changed
    }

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

    /**
     * Merges a zip into this dataset and returns the number of recordings added.
     * Takes this app's own export, or a DSP loader's trigger clips
     * (`clips/<id>.wav` with `clips.jsonl`).
     */
    @Synchronized
    fun import(input: InputStream): Int {
        var incoming = emptyList<Recording>()
        var clips = ""
        val have = all().map { it.id }.toSet()
        val staged = File(dir, "import.tmp").apply { deleteRecursively(); mkdirs() }
        try {
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (e.name == "manifest.json") {
                        incoming = JSON.decodeFromString<Manifest>(zip.readBytes().decodeToString()).recordings
                    } else if (e.name == "clips.jsonl") {
                        clips = zip.readBytes().decodeToString()
                    } else {
                        // only ever write plain audio/<id>.wav names, never a path from the zip
                        val id = AUDIO_ENTRY.matchEntire(e.name)?.groupValues?.get(1) ?: continue
                        File(staged, "$id.wav").outputStream().use { zip.copyTo(it) }
                    }
                }
            }
            val fromClips = clips.lineSequence().filter { it.isNotBlank() }.map { dspClip(it, staged) }.filterNotNull()
            val fresh = (incoming + fromClips)
                .filter { it.id !in have && SAFE_ID.matches(it.id) && File(staged, "${it.id}.wav").exists() }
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

    /** One line of a DSP loader's `clips.jsonl`. */
    private fun dspClip(line: String, staged: File): Recording? {
        val clip = JSON.decodeFromString<DspClip>(line)
        val wav = File(staged, "${clip.id}.wav")
        if (!SAFE_ID.matches(clip.id) || !wav.exists()) return null
        val audio = Wav.read(wav)
        // the trigger is at the end of the clip, so the word is the last thing said
        val spoken = Segmenter.words(audio).lastOrNull()
        val wake = clip.label == "wake"
        return Recording(
            id = clip.id,
            kind = if (clip.label == "not_wake") Kind.SPEECH else Kind.WAKE,
            mode = Mode.TRIGGER,
            source = "DSP",
            durationMs = audio.size / (SAMPLE_RATE / 1000),
            createdAt = clip.time,
            segments = if (wake && spoken != null) listOf(spoken) else emptyList(),
            trigger = if (clip.outcome == "accepted") Trigger.DETECTED else Trigger.NEAR_MISS,
            reviewed = clip.label != null,
            repeated = clip.repeatedAfterReject,
        )
    }

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
        val SAFE_ID = Regex("[A-Za-z0-9_-]+")
        val AUDIO_ENTRY = Regex("(?:audio|clips)/([A-Za-z0-9_-]+)\\.wav")
    }
}
