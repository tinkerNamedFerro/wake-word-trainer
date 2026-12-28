package wwt

import wwt.data.Segment
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import wwt.audio.SAMPLE_RATE
import wwt.audio.Segmenter
import wwt.audio.Wav
import wwt.data.Dataset
import wwt.data.Kind
import wwt.data.Mode
import wwt.data.Recording

/** Room noise with a 0.6 s tone burst starting at each of [atMs]. */
fun bursts(totalMs: Int, atMs: List<Int>, level: Int = 6000, noise: Int = 40, seed: Int = 1): ShortArray {
    val rng = Random(seed)
    val out = ShortArray(totalMs * 16) { rng.nextInt(-noise, noise + 1).toShort() }
    for (start in atMs) {
        for (i in 0 until 600 * 16) {
            val at = start * 16 + i
            if (at < out.size) out[at] = (out[at] + level * sin(2 * Math.PI * 300 * i / SAMPLE_RATE)).toInt().toShort()
        }
    }
    return out
}

class DataTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun wavRoundTripAndStreamingWriter() {
        val samples = ShortArray(5000) { (it * 13 % 4000 - 2000).toShort() }
        val a = tmp.newFile("a.wav")
        Wav.write(a, samples)
        assertArrayEquals(samples, Wav.read(a))

        val b = File(tmp.root, "b.wav")
        Wav.Writer(b).use {
            it.write(samples, 1000)
            it.flush()
            assertEquals(1000, Wav.read(b).size)
            it.write(samples, 5000)
        }
        assertEquals(6000, Wav.read(b).size)
    }

    @Test
    fun segmenterFindsEachUtterance() {
        val starts = listOf(1000, 3000, 5000, 7000)
        for (level in listOf(12000, 300)) { // close to the phone and far away
            val found = Segmenter.segments(bursts(9000, starts, level = level, noise = 20))
            assertEquals("level $level", starts.size, found.size)
            found.zip(starts).forEach { (s, at) ->
                assertTrue("start ${s.startMs} near $at", kotlin.math.abs(s.startMs - at) <= 40)
                assertTrue("end ${s.endMs} near ${at + 600}", kotlin.math.abs(s.endMs - at - 600) <= 60)
            }
        }
    }

    @Test
    fun segmenterIgnoresSteadyNoise() {
        assertTrue(Segmenter.segments(bursts(5000, emptyList(), noise = 500)).isEmpty())
        assertTrue(Segmenter.segments(ShortArray(16000)).isEmpty())
        assertTrue(Segmenter.segments(ShortArray(0)).isEmpty())
    }

    private fun Dataset.addClip(id: String, kind: Kind = Kind.WAKE) {
        Wav.write(audioFile(id), bursts(2000, listOf(500)))
        add(Recording(id = id, kind = kind, mode = Mode.SNIPPET, durationMs = 2000))
    }

    @Test
    fun datasetPersistsExportsAndImports() {
        val a = Dataset(tmp.newFolder("a"))
        a.addClip("one")
        a.addClip("two", Kind.SPEECH)
        a.update("two") { it.copy(kind = Kind.BACKGROUND) }
        assertEquals(Kind.BACKGROUND, Dataset(a.dir).all().first { it.id == "two" }.kind)

        val zip = ByteArrayOutputStream().also { a.export(it) }.toByteArray()
        val b = Dataset(tmp.newFolder("b"))
        b.addClip("one")
        assertEquals(1, b.import(ByteArrayInputStream(zip)))
        assertEquals(setOf("one", "two"), b.all().map { it.id }.toSet())
        assertTrue(b.audioFile("two").exists())

        a.delete("one")
        assertFalse(a.audioFile("one").exists())
        assertEquals(1, a.all().size)
    }

    @Test
    fun importsTheDspLoadersTriggerClips() {
        val wav = tmp.newFile("c.wav").also { Wav.write(it, bursts(3000, listOf(2000))) }.readBytes()
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for (id in listOf("a", "b", "c")) {
                zip.putNextEntry(ZipEntry("clips/$id.wav"))
                zip.write(wav)
            }
            zip.putNextEntry(ZipEntry("clips.jsonl"))
            zip.write(
                """
                {"id":"a","file":"clips/a.wav","time":5,"outcome":"rejected","label":"wake","repeated_after_reject":true}
                {"id":"b","file":"clips/b.wav","time":6,"outcome":"accepted","label":"not_wake","phrase":"computer"}
                {"id":"c","file":"clips/c.wav","time":7,"outcome":"accepted","label":null,"cutoff":0.9}
                """.trimIndent().toByteArray(),
            )
        }
        val set = Dataset(tmp.newFolder("dsp"))
        // audio entries are named audio/ in our export and clips/ in the loader's
        assertEquals(3, set.import(ByteArrayInputStream(bytes.toByteArray())))
        val by = set.all().associateBy { it.id }
        assertEquals(Kind.WAKE, by.getValue("a").kind)
        assertTrue(by.getValue("a").repeated && by.getValue("a").reviewed)
        assertEquals(1, by.getValue("a").segments.size)
        assertEquals(Kind.SPEECH, by.getValue("b").kind)
        assertFalse(by.getValue("c").reviewed)
    }

    /** Words with the room still sounding between them, as from across it. */
    private fun echoing(): ShortArray {
        val words = bursts(5000, listOf(1000, 2100, 3200), level = 8000, noise = 20)
        val room = java.util.Random(3)
        for (i in 16 * 1000 until 16 * 3800) {
            words[i] = (words[i] + room.nextGaussian() * 900).toInt().coerceIn(-32768, 32767).toShort()
        }
        return words
    }

    @Test
    fun splitsWordsThatRunTogether() {
        assertEquals(1, Segmenter.segments(echoing()).size)
        val words = Segmenter.words(echoing())
        assertEquals("$words", 3, words.size)
        assertTrue("$words", words.all { it.endMs - it.startMs <= Segmenter.WORD_MAX_MS })
    }

    @Test
    fun wordsStayApartWhenPartOfTheRecordingIsNoisier() {
        val starts = List(12) { 1000 + it * 2500 }
        val audio = bursts(32_000, starts, level = 5000, noise = 1)
        val rng = Random(3)
        for (block in 0 until 320) {
            val hiss = (if (block < 160) 150 else 15) + rng.nextInt(100)
            for (i in block * 1600 until (block + 1) * 1600) audio[i] = (audio[i] + rng.nextInt(-hiss, hiss + 1)).toShort()
        }
        val words = Segmenter.words(audio)
        assertEquals("$words", starts.size, words.size)
        words.zip(starts).forEach { (w, at) ->
            assertEquals(at.toDouble(), w.startMs.toDouble(), 150.0)
            assertEquals(at + 600.0, w.endMs.toDouble(), 150.0)
        }
    }

    /** A tone for each `from to to` (ms) over a quiet floor. */
    private fun pieces(vararg at: Pair<Int, Int>): ShortArray {
        val out = bursts(4000, emptyList(), noise = 20)
        for ((from, to) in at) {
            for (i in from * 16 until to * 16) out[i] = (6000 * kotlin.math.sin(2 * Math.PI * 300 * i / 16_000)).toInt().toShort()
        }
        return out
    }

    @Test
    fun piecesOfAWordAreJoinedAndStrayOnesDropped() {
        // one word whose middle dropped out, and a click on its own
        val words = Segmenter.words(pieces(1000 to 1220, 1450 to 1750, 3000 to 3150))
        assertEquals("$words", 1, words.size)
        assertEquals(1000.0, words[0].startMs.toDouble(), 60.0)
        assertEquals(1750.0, words[0].endMs.toDouble(), 60.0)
    }

    @Test
    fun remarksOldRecordingsButNotHandEditedOnes() {
        val set = Dataset(tmp.newFolder("remark"))
        fun add(id: String, segments: List<Segment>, mode: Mode = Mode.SPAM) {
            Wav.write(set.audioFile(id), echoing())
            set.add(Recording(id = id, kind = Kind.WAKE, mode = mode, durationMs = 5000, createdAt = 1, segments = segments))
        }
        add("old", listOf(Segment(1000, 3800)))
        add("edited", listOf(Segment(1000, 3800, rejected = true)))
        add("single", listOf(Segment(1000, 3800)), Mode.SNIPPET)
        assertEquals(1, set.remark())
        val by = set.all().associateBy { it.id }
        assertEquals(3, by.getValue("old").segments.size)
        assertEquals(1, by.getValue("edited").segments.size)
        assertEquals(1, by.getValue("single").segments.size)
        assertEquals(0, set.remark())
    }

    @Test
    fun importNeverWritesOutsideTheDataset() {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("""{"recordings":[{"id":"../../evil","kind":"WAKE","mode":"SNIPPET"}]}""".toByteArray())
            zip.putNextEntry(ZipEntry("audio/../../../evil.wav"))
            zip.write(ByteArray(100))
        }
        val dir = tmp.newFolder("nest", "deeper", "set")
        assertEquals(0, Dataset(dir).import(ByteArrayInputStream(bytes.toByteArray())))
        assertFalse(tmp.root.walk().any { it.name == "evil.wav" })
    }
}
