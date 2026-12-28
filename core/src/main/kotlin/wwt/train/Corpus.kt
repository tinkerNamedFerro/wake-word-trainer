package wwt.train

import kotlin.math.abs
import kotlin.math.pow
import kotlin.random.Random
import wwt.audio.SAMPLE_RATE
import wwt.audio.Segmenter
import wwt.audio.Wav
import wwt.data.Dataset
import wwt.data.Kind
import wwt.data.Recording
import wwt.data.Segment
import wwt.frontend.MicroFrontend
import wwt.model.Sample
import wwt.model.Spec

private const val MS = SAMPLE_RATE / 1000
private val WINDOW_SAMPLES = (Spec.WINDOW_FRAMES - 1) * MicroFrontend.STEP + MicroFrontend.WINDOW

/** Audio before the window so the frontend's noise estimate has settled, as when it runs all day. */
private const val WARMUP_SAMPLES = SAMPLE_RATE

/** Front-end output kept as the raw 16-bit values: a quarter the memory of floats. */
class Features(val data: ShortArray) {
    val frames get() = data.size / Spec.FEATURES

    fun window(startFrame: Int, into: FloatArray = FloatArray(Spec.WINDOW_FRAMES * Spec.FEATURES)): FloatArray {
        val from = startFrame * Spec.FEATURES
        for (i in into.indices) into[i] = (data[from + i].toInt() and 0xFFFF) * MicroFrontend.FLOAT_SCALE
        return into
    }

    fun all(): FloatArray = FloatArray(data.size) { (data[it].toInt() and 0xFFFF) * MicroFrontend.FLOAT_SCALE }

    companion object {
        /** Frames saved as little-endian uint16, 40 to a frame. */
        fun read(file: java.io.File): Features {
            val values = (file.length() / 2).toInt()
            require(values >= Spec.WINDOW_FRAMES * Spec.FEATURES && values % Spec.FEATURES == 0) {
                "${file.name} is not a feature file"
            }
            val out = ShortArray(values)
            java.io.RandomAccessFile(file, "r").use { f ->
                val part = 1 shl 29 // bytes; one mapping may not pass 2 GB
                var at = 0L
                while (at < file.length()) {
                    val n = minOf(part.toLong(), file.length() - at)
                    f.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, at, n)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        .get(out, (at / 2).toInt(), (n / 2).toInt())
                    at += n
                }
            }
            return Features(out)
        }

        fun of(audio: ShortArray, frontend: MicroFrontend = MicroFrontend()): Features {
            val frames = if (audio.size < MicroFrontend.WINDOW) 0 else (audio.size - MicroFrontend.WINDOW) / MicroFrontend.STEP + 1
            val out = ShortArray(frames * Spec.FEATURES)
            var at = 0
            frontend.reset()
            frontend.process(audio) { f -> for (v in f) out[at++] = v.toShort() }
            return Features(out)
        }
    }
}

class Window(val features: Features, val start: Int, val label: Float, val weight: Float = 1f) {
    fun sample(): Sample = Sample(features.window(start), label, weight)
}

/** A single word or phrase to be judged in context. */
class Utterance(val audio: ShortArray, val segment: Segment, val kind: Kind, val source: String)

/** A stretch without the wake command. */
class Stretch(
    val audio: ShortArray,
    val kind: Kind,
    val source: String,
    /** Level-changed versions to learn from; null uses the default for recordings. */
    val copies: Int? = null,
)

/** Recordings split into what is learned from and what only judges the result. */
class Split(
    val positives: List<Utterance>,
    val hardNegatives: List<Utterance>,
    val stretches: List<Stretch>,
    val heldPositives: List<Utterance>,
    val heldHardNegatives: List<Utterance>,
    val heldStretches: List<Stretch>,
) {
    companion object {
        /**
         * Every [fold]th utterance and the last 1/[fold] of each long recording are
         * held out. [extra] is audio from elsewhere that never contains the
         * command; every [fold]th of those is held out whole.
         */
        fun of(dataset: Dataset, fold: Int = 5, extra: List<Stretch> = emptyList()): Split {
            val positives = ArrayList<Utterance>()
            val hard = ArrayList<Utterance>()
            val stretches = ArrayList<Stretch>()
            val heldPositives = ArrayList<Utterance>()
            val heldHard = ArrayList<Utterance>()
            val heldStretches = ArrayList<Stretch>()

            fun stretch(audio: ShortArray, kind: Kind, source: String) {
                // too short to split: learn from all of it
                if (audio.size < 4 * WINDOW_SAMPLES) {
                    stretches.add(Stretch(audio, kind, source))
                    return
                }
                val cut = audio.size - audio.size / fold
                stretches.add(Stretch(audio.copyOfRange(0, cut), kind, source))
                heldStretches.add(Stretch(audio.copyOfRange(cut, audio.size), kind, source))
            }

            var positiveCount = 0
            var hardCount = 0
            val usable = dataset.all().filter { it.reviewed && dataset.audio(it).exists() }.sortedBy { it.id }
            for (r: Recording in usable) {
                val audio = Wav.read(dataset.audio(r))
                // a trigger clip without marked speech is judged as a whole
                val segments = if (r.kind.utterances && r.segments.isEmpty() && r.trigger != null) {
                    listOf(Segment(0, audio.size / MS))
                } else {
                    r.goodSegments
                }
                when (r.kind) {
                    Kind.WAKE -> for (s in segments) {
                        val u = Utterance(audio, s, r.kind, r.id)
                        if (positiveCount++ % fold == fold - 1) heldPositives.add(u) else positives.add(u)
                    }
                    Kind.NORMAL -> for (s in segments) {
                        val u = Utterance(audio, s, r.kind, r.id)
                        if (hardCount++ % fold == fold - 1) heldHard.add(u) else hard.add(u)
                    }
                    Kind.SENTENCE, Kind.SPEECH, Kind.BACKGROUND -> stretch(audio, r.kind, r.id)
                }
            }
            extra.forEachIndexed { i, s ->
                if (i % fold == fold - 1) heldStretches.add(s) else stretches.add(s)
            }
            return Split(positives, hard, stretches, heldPositives, heldHard, heldStretches)
        }
    }
}

class AugmentOptions(
    /** Augmented versions of each command utterance. */
    val positiveCopies: Int = 30,
    val hardNegativeCopies: Int = 10,
    /** Level-changed versions of each long negative recording. */
    val stretchCopies: Int = 3,
    /** Most command windows kept, to bound memory on a phone. */
    val maxPositives: Int = 8000,
    val seed: Int = 1,
)

/** Training windows built from a [Split]. */
class Corpus(
    split: Split,
    private val options: AugmentOptions,
    /** More long negative audio, already as features. */
    more: List<Features> = emptyList(),
    /** Audio known to fool earlier models: half of the long negatives in a batch come from here. */
    private val hardStretches: List<Features> = emptyList(),
    progress: (Float) -> Unit = {},
) {
    val positives = ArrayList<Window>()

    /** The word said the wrong way, and windows that end before the command is complete. */
    val hardNegatives = ArrayList<Window>()

    /** Long negative audio; windows are cut from it at random. */
    val stretches = ArrayList<Features>()

    private val rng = Random(options.seed)
    private val frontend = MicroFrontend()
    private val noise: List<ShortArray> =
        split.stretches.filter { it.kind == Kind.BACKGROUND && it.audio.size > SAMPLE_RATE }.map { it.audio }

    init {
        stretches.addAll(more)
        val total = split.positives.size + split.hardNegatives.size + split.stretches.size
        var done = 0
        fun tick() = progress(++done / total.coerceAtLeast(1).toFloat())

        val copies = if (split.positives.isEmpty()) {
            0
        } else {
            options.positiveCopies.coerceAtMost((options.maxPositives / split.positives.size).coerceAtLeast(1))
        }
        for (u in split.positives) {
            repeat(copies) { copy ->
                positives.add(cut(u, endAfterMs = rng.nextInt(150, 450), augment = copy > 0, label = 1f))
                // the model must wait for the whole word: a window ending half way is not a command
                // (not for an over-long segment, whose first half may hold the whole word)
                val length = u.segment.endMs - u.segment.startMs
                if (copy % 5 == 0 && length <= Segmenter.WORD_MAX_MS) {
                    hardNegatives.add(cut(u, endAfterMs = -length / 2, augment = true, label = 0f))
                }
            }
            tick()
        }
        for (u in split.hardNegatives) {
            repeat(options.hardNegativeCopies) { copy ->
                hardNegatives.add(cut(u, endAfterMs = rng.nextInt(150, 450), augment = copy > 0, label = 0f))
            }
            tick()
        }
        for (s in split.stretches) {
            repeat(s.copies ?: options.stretchCopies) { copy ->
                var audio = if (copy == 0) s.audio else augment(s.audio, 0, s.audio.size)
                // pad short recordings so at least a few windows fit
                val needed = WINDOW_SAMPLES + SAMPLE_RATE
                if (audio.size < needed) audio = audio.copyInto(ShortArray(needed), needed - audio.size)
                stretches.add(Features.of(audio, frontend))
            }
            tick()
        }
    }

    /** A window ending [endAfterMs] after the utterance ends, with the audio that led up to it. */
    private fun cut(u: Utterance, endAfterMs: Int, augment: Boolean, label: Float): Window {
        val end = (u.segment.endMs + endAfterMs) * MS
        val from = end - WINDOW_SAMPLES - WARMUP_SAMPLES
        var audio = slice(u.audio, from, end)
        if (augment) {
            val spoken = (u.segment.startMs * MS - from).coerceIn(0, audio.size)
            val until = (u.segment.endMs * MS - from).coerceIn(spoken, audio.size)
            audio = augment(audio, spoken, until)
        }
        val all = Features.of(audio, frontend)
        val start = all.frames - Spec.WINDOW_FRAMES
        // keep only the window itself
        val kept = all.data.copyOfRange(start * Spec.FEATURES, all.data.size)
        return Window(Features(kept), 0, label)
    }

    /** `audio[from until to]`; outside the recording is filled with a mirror of it, so there are no dead silences. */
    private fun slice(audio: ShortArray, from: Int, to: Int): ShortArray {
        val n = audio.size
        return ShortArray(to - from) {
            var i = from + it
            if (n > 1) {
                val period = 2 * (n - 1)
                i = ((i % period) + period) % period
                if (i >= n) i = period - i
                audio[i]
            } else {
                0
            }
        }
    }

    /** Random level (down to what the DSP's microphones deliver) and random background noise. */
    private fun augment(audio: ShortArray, speechFrom: Int, speechTo: Int): ShortArray {
        var peak = 1
        var i = speechFrom
        while (i < speechTo) {
            peak = maxOf(peak, abs(audio[i].toInt()))
            i++
        }
        val gain = if (rng.nextFloat() < 0.75f) {
            val targetDb = -46f + rng.nextFloat() * 40f
            (32768f * 10f.pow(targetDb / 20f)) / peak
        } else {
            1f
        }.coerceAtMost(60f)

        val out = FloatArray(audio.size) { audio[it] * gain }
        if (rng.nextFloat() < 0.35f) echo(out)
        if (rng.nextFloat() < 0.6f) {
            val snr = rng.nextFloat() * 25f
            val source = if (noise.isNotEmpty() && rng.nextFloat() < 0.8f) noise[rng.nextInt(noise.size)] else null
            val noiseAt = if (source != null) rng.nextInt(source.size) else 0
            var power = 0.0
            val bed = FloatArray(audio.size) {
                val v = if (source != null) source[(noiseAt + it) % source.size].toFloat() else gaussian()
                power += v * v
                v
            }
            val rms = kotlin.math.sqrt(power / audio.size).toFloat()
            if (rms > 0) {
                val wanted = peak * gain * 0.35f * 10f.pow(-snr / 20f)
                val scale = wanted / rms
                for (k in out.indices) out[k] += bed[k] * scale
            }
        }
        return ShortArray(out.size) { out[it].toInt().coerceIn(-32768, 32767).toShort() }
    }

    /** A rough small room: a few dozen decaying reflections over 80 ms, as when speaking from further away. */
    private fun echo(audio: FloatArray) {
        val taps = 24
        val delays = IntArray(taps) { rng.nextInt(3 * MS, 80 * MS) }
        val strength = 0.2f + rng.nextFloat() * 0.5f
        val gains = FloatArray(taps) { (rng.nextFloat() * 2 - 1) * strength * 0.5f * (1f - delays[it] / (80f * MS)) }
        val dry = audio.copyOf()
        for (t in 0 until taps) {
            for (i in delays[t] until audio.size) audio[i] += gains[t] * dry[i - delays[t]]
        }
    }

    private fun gaussian(): Float {
        var s = 0f
        repeat(6) { s += rng.nextFloat() }
        return (s - 3f) * 1.41f
    }

    /**
     * A batch with a quarter command windows; the rest negatives, half of them
     * the hard kind when there are any.
     */
    fun batch(size: Int, rng: Random): List<Sample> {
        require(positives.isNotEmpty()) { "no command utterances to learn from" }
        require(hardNegatives.isNotEmpty() || stretches.isNotEmpty()) { "no negative audio to learn from" }
        val out = ArrayList<Sample>(size)
        val wanted = (size / 4).coerceAtLeast(1)
        repeat(wanted) { out.add(positives[rng.nextInt(positives.size)].sample()) }
        val hardShare = when {
            stretches.isEmpty() -> size - wanted
            else -> (size - wanted) / 2
        }
        if (hardNegatives.isNotEmpty()) {
            repeat(hardShare) { out.add(hardNegatives[rng.nextInt(hardNegatives.size)].sample()) }
        }
        val fooled = if (hardStretches.isEmpty()) 0 else (size - out.size) / 2
        repeat(fooled) { out.add(randomWindow(hardStretches, rng)) }
        while (out.size < size) {
            if (stretches.isEmpty()) {
                out.add(hardNegatives[rng.nextInt(hardNegatives.size)].sample())
            } else {
                out.add(randomWindow(stretches, rng))
            }
        }
        return out
    }

    private fun randomWindow(from: List<Features>, rng: Random): Sample {
        val lengths = from.map { it.frames - Spec.WINDOW_FRAMES + 1 }
        var at = rng.nextInt(lengths.sum())
        var s = 0
        while (at >= lengths[s]) at -= lengths[s++]
        return Window(from[s], at, 0f).sample()
    }
}
