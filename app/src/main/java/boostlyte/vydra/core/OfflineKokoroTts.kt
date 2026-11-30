package boostlyte.vydra.core

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

enum class KokoroModelTier(
    val id: String,
    val label: String,
    val subtitle: String,
    val approxMb: Int,
) {
    FAST(
        id = KokoroModelFiles.FAST_MODEL_ID,
        label = "Fast (v0.19 INT8)",
        subtitle = "~103 MB • 11 voices • Low RAM",
        approxMb = 103,
    ),
    QUALITY(
        id = KokoroModelFiles.QUALITY_MODEL_ID,
        label = "Studio Pro (v1.0 FP32)",
        subtitle = "~349 MB • 28 voices + lexicons • Best quality",
        approxMb = 349,
    ),
    ;

    companion object {
        fun fromId(id: String?): KokoroModelTier =
            entries.firstOrNull { it.id == id } ?: FAST
    }
}

data class KokoroVoice(
    val id: String,
    val sid: Int,
    val displayName: String,
    val chipLabel: String,
    val accent: String,
    val female: Boolean,
    val description: String,
)

/**
 * Pure-Kotlin script sanitizer, anti-hallucination sentence/clause chunker, and audio post-processor
 * for Kokoro TTS output. Kept self-contained so all chunking and DSP logic is unit-tested on JVM.
 */
object KokoroAudioPostProcessor {
    const val KOKORO_NATIVE_SAMPLE_RATE = 24_000
    const val TIMELINE_WAV_SAMPLE_RATE = 48_000
    const val DEFAULT_MAX_CHUNK_CHARS = 150
    const val DEFAULT_MAX_CHUNK_WORDS = 28

    private val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?])\\s+|\\n+")
    private val CLAUSE_SPLIT_REGEX = Regex("(?<=[,;:])\\s+")
    private val PCT_REGEX = Regex("(\\d+(?:\\.\\d+)?)%")
    private val USD_REGEX = Regex("\\$(\\d+(?:,\\d{3})*(?:\\.\\d+)?)")
    private val EUR_REGEX = Regex("€(\\d+(?:,\\d{3})*(?:\\.\\d+)?)")
    private val GBP_REGEX = Regex("£(\\d+(?:,\\d{3})*(?:\\.\\d+)?)")
    private val AMP_REGEX = Regex("(?<=\\w)\\s*&\\s*(?=\\w)")
    private val PLUS_REGEX = Regex("(?<=\\w)\\s+\\+\\s+(?=\\w)")

    /**
     * Normalizes symbols and formatting that can cause phonemizer stumbles, mispronunciations,
     * or end-of-phrase hallucinations in Kokoro.
     */
    fun normalizeScriptForSpeech(rawText: String): String {
        var s = rawText
            .replace('\r', '\n')
            .replace('“', '"')
            .replace('”', '"')
            .replace('‘', '\'')
            .replace('’', '\'')
            .replace("—", ", ")
            .replace("–", ", ")
            .replace("…", "...")
            .replace(Regex("[\\u200B-\\u200D\\uFEFF]"), "")
            .replace(Regex("[*_`#~|]"), " ")

        s = USD_REGEX.replace(s) { "${it.groupValues[1].replace(",", "")} dollars" }
        s = EUR_REGEX.replace(s) { "${it.groupValues[1].replace(",", "")} euros" }
        s = GBP_REGEX.replace(s) { "${it.groupValues[1].replace(",", "")} pounds" }
        s = PCT_REGEX.replace(s) { "${it.groupValues[1]} percent" }
        s = AMP_REGEX.replace(s, " and ")
        s = PLUS_REGEX.replace(s, " plus ")
        return s.trim()
    }

    /**
     * ALWAYS chunks the script into tight natural phrases/sentences (bounded by both [maxChars] and
     * [maxWords]) so Kokoro never receives an oversized script block that causes slurring, skipped
     * phrases, mispronunciations, or phoneme-window hallucinations.
     */
    fun splitTextIntoChunks(
        rawText: String,
        maxChars: Int = DEFAULT_MAX_CHUNK_CHARS,
        maxWords: Int = DEFAULT_MAX_CHUNK_WORDS,
    ): List<String> {
        val normalized = normalizeScriptForSpeech(rawText)
        if (normalized.isEmpty()) return emptyList()
        val charLimit = maxChars.coerceAtLeast(40)
        val wordLimit = maxWords.coerceAtLeast(8)
        val out = ArrayList<String>()

        fun wordCount(text: String): Int = text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }

        fun appendTerminated(piece: String) {
            val trimmed = piece.replace(Regex("\\s+"), " ").trim()
            if (trimmed.isEmpty()) return
            // Ensure each chunk closes with natural terminal or pause punctuation so Kokoro lands cleanly
            val last = trimmed.last()
            val closed = if (last == '.' || last == '!' || last == '?' || last == ',' || last == ';') {
                trimmed
            } else {
                "$trimmed."
            }
            out += closed
        }

        fun splitByWords(phrase: String) {
            val words = phrase.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val buf = StringBuilder()
            var wordsInBuf = 0
            for (word in words) {
                val nextLen = if (buf.isEmpty()) word.length else buf.length + 1 + word.length
                if (buf.isNotEmpty() && (nextLen > charLimit || wordsInBuf >= wordLimit)) {
                    appendTerminated(buf.toString())
                    buf.clear()
                    wordsInBuf = 0
                }
                if (buf.isNotEmpty()) buf.append(' ')
                buf.append(word)
                wordsInBuf++
            }
            if (buf.isNotEmpty()) appendTerminated(buf.toString())
        }

        for (sentence in normalized.split(SENTENCE_SPLIT_REGEX)) {
            val s = sentence.replace(Regex("\\s+"), " ").trim()
            if (s.isEmpty()) continue
            if (s.length <= charLimit && wordCount(s) <= wordLimit) {
                appendTerminated(s)
                continue
            }

            val current = StringBuilder()
            var currentWords = 0
            for (clause in s.split(CLAUSE_SPLIT_REGEX)) {
                val c = clause.trim()
                if (c.isEmpty()) continue
                val cWords = wordCount(c)
                if (c.length > charLimit || cWords > wordLimit) {
                    if (current.isNotEmpty()) {
                        appendTerminated(current.toString())
                        current.clear()
                        currentWords = 0
                    }
                    splitByWords(c)
                } else if (
                    current.isNotEmpty() &&
                    (current.length + 1 + c.length > charLimit || currentWords + cWords > wordLimit)
                ) {
                    appendTerminated(current.toString())
                    current.clear()
                    current.append(c)
                    currentWords = cWords
                } else {
                    if (current.isNotEmpty()) current.append(' ')
                    current.append(c)
                    currentWords += cWords
                }
            }
            if (current.isNotEmpty()) appendTerminated(current.toString())
        }
        return out
    }

    /**
     * Replaces non-finite values, trims dead silence past [padMs], and applies gentle 5 ms fades.
     */
    fun sanitizeAndTrimChunk(
        samples: FloatArray,
        sampleRate: Int,
        silenceThreshold: Float = 0.002f,
        padMs: Int = 25,
    ): FloatArray {
        if (samples.isEmpty()) return FloatArray(0)
        val clean = FloatArray(samples.size) { i ->
            val v = samples[i]
            if (v.isFinite()) v.coerceIn(-1.5f, 1.5f) else 0f
        }
        var first = -1
        var last = -1
        for (i in clean.indices) {
            if (abs(clean[i]) >= silenceThreshold) {
                if (first < 0) first = i
                last = i
            }
        }
        if (first < 0) return FloatArray(0)
        val pad = ((sampleRate.toLong() * padMs) / 1000L).toInt().coerceAtLeast(0)
        val start = (first - pad).coerceAtLeast(0)
        val end = (last + pad + 1).coerceAtMost(clean.size)
        val trimmed = clean.copyOfRange(start, end)
        val fadeSamples = min(trimmed.size / 4, ((sampleRate * 5L) / 1000L).toInt().coerceAtLeast(16))
        for (i in 0 until fadeSamples) {
            val g = (i + 1).toFloat() / fadeSamples.toFloat()
            trimmed[i] *= g
            trimmed[trimmed.lastIndex - i] *= g
        }
        return trimmed
    }

    fun pitchStepToSemitones(pitchStep: Int): Double = when (pitchStep.coerceIn(-2, 2)) {
        -2 -> -2.5
        -1 -> -1.25
        1 -> 1.25
        2 -> 2.5
        else -> 0.0
    }

    /**
     * Granular Hann-windowed mono pitch shifter keeping duration 1:1.
     */
    fun applyPitchShiftMono(samples: FloatArray, sampleRate: Int, semitones: Double): FloatArray {
        if (samples.isEmpty() || abs(semitones) < 0.05) return samples
        val ratio = 2.0.pow(semitones / 12.0)
        val winSize = ((sampleRate * 0.042).toInt()).coerceIn(384, 4096)
        val ringCap = winSize * 4
        val ring = FloatArray(ringCap)
        val out = FloatArray(samples.size)
        var writePos = 0
        var phA = 0.0
        val phStep = (1.0 - ratio) / winSize.toDouble()

        fun readRing(pos: Double): Float {
            var p = pos % ringCap
            if (p < 0) p += ringCap
            val i0 = p.toInt() % ringCap
            val i1 = (i0 + 1) % ringCap
            val frac = (p - p.toInt()).toFloat()
            return ring[i0] * (1f - frac) + ring[i1] * frac
        }

        for (i in samples.indices) {
            ring[writePos] = samples[i]
            phA = ((phA + phStep) % 1.0 + 1.0) % 1.0
            val phB = (phA + 0.5) % 1.0
            val delayA = phA * winSize + 4.0
            val delayB = phB * winSize + 4.0
            val wA = (0.5 * (1.0 - cos(2.0 * PI * phA))).toFloat()
            val wB = (0.5 * (1.0 - cos(2.0 * PI * phB))).toFloat()
            val norm = (wA + wB).coerceAtLeast(1e-4f)
            val s = (readRing(writePos.toDouble() - delayA) * wA +
                readRing(writePos.toDouble() - delayB) * wB) / norm
            out[i] = if (s.isFinite()) s else 0f
            writePos = (writePos + 1) % ringCap
        }
        return out
    }

    fun normalizePeak(samples: FloatArray, targetPeak: Float = 0.88f): FloatArray {
        if (samples.isEmpty()) return samples
        var maxAbs = 0f
        for (s in samples) {
            val a = if (s.isFinite()) abs(s) else 0f
            if (a > maxAbs) maxAbs = a
        }
        if (maxAbs < 1e-5f) return samples
        val gain = (targetPeak / maxAbs).coerceIn(0.1f, 2.2f)
        return FloatArray(samples.size) { i ->
            val v = samples[i]
            if (v.isFinite()) (v * gain).coerceIn(-0.99f, 0.99f) else 0f
        }
    }

    fun upsampleLinear(samples: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (samples.isEmpty() || srcRate <= 0 || dstRate <= 0 || srcRate == dstRate) return samples
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = max(1, (samples.size / ratio).toInt())
        val lastIdx = samples.lastIndex
        return FloatArray(outLen) { i ->
            val pos = i * ratio
            val i0 = pos.toInt().coerceIn(0, lastIdx)
            val i1 = (i0 + 1).coerceAtMost(lastIdx)
            val frac = (pos - i0).toFloat()
            samples[i0] * (1f - frac) + samples[i1] * frac
        }
    }

    fun writeMonoPcm16Wav(samples: FloatArray, sampleRate: Int, outFile: File) {
        outFile.parentFile?.mkdirs()
        val dataBytes = (samples.size.toLong() * 2L).coerceAtMost(0x7FFF_FF00L)
        val totalFrames = (dataBytes / 2L).toInt()
        FileOutputStream(outFile).buffered(65536).use { out ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt((36L + dataBytes).toInt())
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16)
            header.putShort(1) // PCM
            header.putShort(1) // mono
            header.putInt(sampleRate)
            header.putInt(sampleRate * 2)
            header.putShort(2)
            header.putShort(16)
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataBytes.toInt())
            out.write(header.array())

            val chunk = ByteArray(16_384)
            var bi = 0
            for (i in 0 until totalFrames) {
                val f = samples[i]
                val clamped = if (f.isFinite()) f.coerceIn(-1f, 1f) else 0f
                val s = (clamped * 32767f).toInt().coerceIn(-32768, 32767)
                chunk[bi++] = (s and 0xFF).toByte()
                chunk[bi++] = ((s ushr 8) and 0xFF).toByte()
                if (bi >= chunk.size) {
                    out.write(chunk, 0, bi)
                    bi = 0
                }
            }
            if (bi > 0) out.write(chunk, 0, bi)
        }
    }
}

/**
 * 100% offline Kokoro neural TTS engine backed by sherpa-onnx.
 * Supports two selectable model tiers:
 * - [KokoroModelTier.FAST]: kokoro-int8-en-v0_19 (~103 MB, 11 voices, lightweight for 2GB RAM)
 * - [KokoroModelTier.QUALITY]: kokoro-multi-lang-v1_0 (~349 MB, 28 US/UK voices + pronunciation lexicons, best YouTube quality)
 */
object OfflineKokoroTts {
    val fastVoices: List<KokoroVoice> = listOf(
        KokoroVoice("af_bella", 1, "Bella", "Bella (US ♀)", "American English", true, "Warm, expressive storytelling — top pick for YouTube narration."),
        KokoroVoice("am_adam", 5, "Adam", "Adam (US ♂)", "American English", false, "Deep, confident male narrator ideal for essays & documentaries."),
        KokoroVoice("am_michael", 6, "Michael", "Michael (US ♂)", "American English", false, "Crisp, energetic presenter great for tutorials & explainers."),
        KokoroVoice("af_sky", 4, "Sky", "Sky (US ♀)", "American English", true, "Bright, upbeat host suited for shorts, vlogs & listicles."),
        KokoroVoice("af_sarah", 3, "Sarah", "Sarah (US ♀)", "American English", true, "Calm, balanced narration for guides & educational videos."),
        KokoroVoice("af_nicole", 2, "Nicole", "Nicole (US ♀)", "American English", true, "Soft, intimate close-mic tone."),
        KokoroVoice("bf_emma", 7, "Emma", "Emma (UK ♀)", "British English", true, "Polished British narration for cinematic & commentary channels."),
        KokoroVoice("bm_george", 9, "George", "George (UK ♂)", "British English", false, "Authoritative British storyteller."),
        KokoroVoice("bm_lewis", 10, "Lewis", "Lewis (UK ♂)", "British English", false, "Warm British host for history & tech breakdowns."),
        KokoroVoice("bf_isabella", 8, "Isabella", "Isabella (UK ♀)", "British English", true, "Natural conversational British voice."),
        KokoroVoice("af", 0, "Alloy Mix", "Alloy Mix (US ♀)", "American English", true, "Balanced default blend."),
    )

    // Curated English voices matching kokoro-multi-lang-v1_0 voices.bin indices (0..27)
    val studioProVoices: List<KokoroVoice> = listOf(
        KokoroVoice("af_heart", 3, "Heart", "Heart (US ♀ ★)", "American English", true, "Kokoro v1.0 flagship voice — most natural, human YouTube narration."),
        KokoroVoice("af_bella", 2, "Bella", "Bella (US ♀)", "American English", true, "Rich, emotional storytelling voice for commentary & top-10s."),
        KokoroVoice("am_adam", 11, "Adam", "Adam (US ♂ ★)", "American English", false, "Deep signature YouTube narrator for viral explainers & essays."),
        KokoroVoice("am_fenrir", 14, "Fenrir", "Fenrir (US ♂)", "American English", false, "Bold, cinematic bass tone great for trailers & mysteries."),
        KokoroVoice("am_michael", 16, "Michael", "Michael (US ♂)", "American English", false, "Clear, upbeat studio host for tech & tutorials."),
        KokoroVoice("am_onyx", 17, "Onyx", "Onyx (US ♂)", "American English", false, "Smooth, authoritative baritone for documentaries."),
        KokoroVoice("af_nova", 7, "Nova", "Nova (US ♀)", "American English", true, "Modern, energetic creator voice for fast-paced edits."),
        KokoroVoice("af_aoede", 1, "Aoede", "Aoede (US ♀)", "American English", true, "Clean, articulate presenter voice."),
        KokoroVoice("af_kore", 5, "Kore", "Kore (US ♀)", "American English", true, "Bright, crisp narration for shorts & reels."),
        KokoroVoice("af_sky", 10, "Sky", "Sky (US ♀)", "American English", true, "Friendly, approachable vlog tone."),
        KokoroVoice("af_sarah", 9, "Sarah", "Sarah (US ♀)", "American English", true, "Calm, steady voice for educational explainers."),
        KokoroVoice("af_nicole", 6, "Nicole", "Nicole (US ♀)", "American English", true, "Warm, soft ASMR-style narration."),
        KokoroVoice("bf_emma", 21, "Emma", "Emma (UK ♀ ★)", "British English", true, "Refined British studio narrator."),
        KokoroVoice("bm_george", 26, "George", "George (UK ♂ ★)", "British English", false, "Classic crisp British documentary voice."),
        KokoroVoice("bm_fable", 25, "Fable", "Fable (UK ♂)", "British English", false, "Expressive British storyteller."),
        KokoroVoice("bm_lewis", 27, "Lewis", "Lewis (UK ♂)", "British English", false, "Warm British presenter."),
        KokoroVoice("bf_alice", 20, "Alice", "Alice (UK ♀)", "British English", true, "Clean British conversational voice."),
        KokoroVoice("am_puck", 18, "Puck", "Puck (US ♂)", "American English", false, "Playful, dynamic narration for gaming & commentary."),
        KokoroVoice("am_echo", 12, "Echo", "Echo (US ♂)", "American English", false, "Balanced, neutral studio male voice."),
        KokoroVoice("am_liam", 15, "Liam", "Liam (US ♂)", "American English", false, "Youthful, casual creator voice."),
        KokoroVoice("af_jessica", 4, "Jessica", "Jessica (US ♀)", "American English", true, "Clear everyday American female voice."),
        KokoroVoice("af_river", 8, "River", "River (US ♀)", "American English", true, "Relaxed, grounded narration."),
        KokoroVoice("af_alloy", 0, "Alloy", "Alloy (US ♀)", "American English", true, "Versatile balanced studio tone."),
        KokoroVoice("bf_isabella", 22, "Isabella", "Isabella (UK ♀)", "British English", true, "Polite, natural UK narration."),
        KokoroVoice("bf_lily", 23, "Lily", "Lily (UK ♀)", "British English", true, "Gentle British voiceover."),
        KokoroVoice("bm_daniel", 24, "Daniel", "Daniel (UK ♂)", "British English", false, "Formal British narrator."),
        KokoroVoice("am_eric", 13, "Eric", "Eric (US ♂)", "American English", false, "Direct, matter-of-fact narrator."),
        KokoroVoice("am_santa", 19, "Nick", "Nick (US ♂)", "American English", false, "Booming character narrator."),
    )

    val voices: List<KokoroVoice> get() = fastVoices

    val defaultVoice: KokoroVoice get() = fastVoices.first()

    fun voicesFor(tier: KokoroModelTier): List<KokoroVoice> =
        when (tier) {
            KokoroModelTier.FAST -> fastVoices
            KokoroModelTier.QUALITY -> studioProVoices
        }

    fun defaultVoiceFor(tier: KokoroModelTier): KokoroVoice = voicesFor(tier).first()

    fun findVoice(idOrName: String, tier: KokoroModelTier = KokoroModelTier.FAST): KokoroVoice {
        val list = voicesFor(tier)
        val q = idOrName.trim()
        return list.firstOrNull { it.id.equals(q, ignoreCase = true) }
            ?: list.firstOrNull { it.displayName.equals(q, ignoreCase = true) }
            ?: list.first()
    }

    fun modelPackage(tier: KokoroModelTier = KokoroModelTier.FAST): ModelPackage =
        kokoroModels().firstOrNull { it.id == tier.id } ?: kokoroModels().first()

    fun isInstalled(tier: KokoroModelTier = KokoroModelTier.FAST): Boolean =
        KokoroModelFiles.isInstalled(File(modelPackage(tier).dir))

    private val engineLock = Any()
    private var cachedEngine: OfflineTts? = null
    private var cachedDirPath: String = ""

    fun trimMemory() {
        val toRelease: OfflineTts?
        synchronized(engineLock) {
            toRelease = cachedEngine
            cachedEngine = null
            cachedDirPath = ""
        }
        runCatching { toRelease?.release() }
    }

    private fun getOrCreateEngine(tier: KokoroModelTier): OfflineTts {
        val pkgDir = File(modelPackage(tier).dir)
        val modelDir = KokoroModelFiles.resolveModelDir(pkgDir)
            ?: throw MobileException("Download ${tier.label} first.")
        val onnxFile = KokoroModelFiles.resolveOnnxFile(modelDir)
            ?: throw MobileException("Kokoro ONNX model file is missing. Please download it again.")
        val voicesFile = File(modelDir, "voices.bin")
        val tokensFile = File(modelDir, "tokens.txt")
        val espeakDir = File(modelDir, "espeak-ng-data")
        if (!voicesFile.isFile || !tokensFile.isFile || !espeakDir.isDirectory) {
            throw MobileException("Kokoro voice files are incomplete. Please download them again.")
        }
        val lexiconPaths = KokoroModelFiles.resolveLexiconPaths(modelDir)

        synchronized(engineLock) {
            val existing = cachedEngine
            if (existing != null && cachedDirPath == modelDir.absolutePath) {
                return existing
            }
            runCatching { existing?.release() }
            cachedEngine = null

            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 2)
            val kokoroCfg = OfflineTtsKokoroModelConfig(
                model = onnxFile.absolutePath,
                voices = voicesFile.absolutePath,
                tokens = tokensFile.absolutePath,
                dataDir = espeakDir.absolutePath,
                lexicon = lexiconPaths,
                lang = "en-us",
                lengthScale = 1.0f,
            )
            val modelCfg = OfflineTtsModelConfig(
                kokoro = kokoroCfg,
                numThreads = threads,
                debug = false,
                provider = "cpu",
            )
            val ttsCfg = OfflineTtsConfig(
                model = modelCfg,
                maxNumSentences = 1,
                silenceScale = 0.2f,
            )
            val created = try {
                OfflineTts(assetManager = null, config = ttsCfg)
            } catch (t: Throwable) {
                throw MobileException("Could not start ${tier.label}: ${t.message ?: "native error"}")
            }
            cachedEngine = created
            cachedDirPath = modelDir.absolutePath
            return created
        }
    }

    /**
     * Synthesizes [text] offline by always splitting the script into bounded chunks and writing
     * [outWavFile] at 48 kHz mono PCM-16 WAV.
     */
    fun synthesizeToWav(
        text: String,
        voiceId: String,
        pace: Double,
        pitchStep: Int,
        outWavFile: File,
        tier: KokoroModelTier = KokoroModelTier.FAST,
        cancel: CancelToken? = null,
        onChunkProgress: (doneChunks: Int, totalChunks: Int) -> Unit = { _, _ -> },
    ): File {
        val chunks = KokoroAudioPostProcessor.splitTextIntoChunks(text)
        if (chunks.isEmpty()) throw MobileException("Type some text first.")

        val voice = findVoice(voiceId, tier)
        val speed = pace.toFloat().coerceIn(0.5f, 2.0f)
        val tts = getOrCreateEngine(tier)

        var nativeRate = KokoroAudioPostProcessor.KOKORO_NATIVE_SAMPLE_RATE
        val renderedChunks = ArrayList<FloatArray>(chunks.size)
        onChunkProgress(0, chunks.size)

        for ((idx, chunk) in chunks.withIndex()) {
            if (cancel?.isCancelled() == true) throw MobileException("Speech generation cancelled.")
            val generated = synchronized(engineLock) {
                if (cancel?.isCancelled() == true) throw MobileException("Speech generation cancelled.")
                tts.generate(text = chunk, sid = voice.sid, speed = speed)
            }
            if (generated.sampleRate > 0) nativeRate = generated.sampleRate
            val cleaned = KokoroAudioPostProcessor.sanitizeAndTrimChunk(generated.samples, nativeRate)
            if (cleaned.isNotEmpty()) renderedChunks += cleaned
            onChunkProgress(idx + 1, chunks.size)
        }

        if (renderedChunks.isEmpty()) {
            throw MobileException("No audible speech was generated for that text.")
        }

        val pauseSamples = ((nativeRate * 165L) / 1000L).toInt().coerceAtLeast(1)
        val totalNativeSamples = renderedChunks.sumOf { it.size } + (renderedChunks.size - 1) * pauseSamples
        val combined = FloatArray(totalNativeSamples)
        var cursor = 0
        for ((idx, chunk) in renderedChunks.withIndex()) {
            chunk.copyInto(combined, destinationOffset = cursor)
            cursor += chunk.size
            if (idx < renderedChunks.lastIndex) cursor += pauseSamples
        }
        renderedChunks.clear()

        val semitones = KokoroAudioPostProcessor.pitchStepToSemitones(pitchStep)
        val pitched = KokoroAudioPostProcessor.applyPitchShiftMono(combined, nativeRate, semitones)
        val normalized = KokoroAudioPostProcessor.normalizePeak(pitched)
        val upsampled = KokoroAudioPostProcessor.upsampleLinear(
            samples = normalized,
            srcRate = nativeRate,
            dstRate = KokoroAudioPostProcessor.TIMELINE_WAV_SAMPLE_RATE,
        )
        KokoroAudioPostProcessor.writeMonoPcm16Wav(
            samples = upsampled,
            sampleRate = KokoroAudioPostProcessor.TIMELINE_WAV_SAMPLE_RATE,
            outFile = outWavFile,
        )
        return outWavFile
    }

    /**
     * Generates a chunked offline preview WAV (using the user's full script when present, or a
     * voice sample line when blank), cached by signature so repeated listens and "Add" are instant.
     */
    fun generatePreviewWav(
        voiceId: String,
        sampleText: String,
        pace: Double,
        pitchStep: Int,
        cacheDir: File,
        tier: KokoroModelTier = KokoroModelTier.FAST,
        cancel: CancelToken? = null,
        onChunkProgress: (doneChunks: Int, totalChunks: Int) -> Unit = { _, _ -> },
    ): File {
        cacheDir.mkdirs()
        val voice = findVoice(voiceId, tier)
        val trimmed = sampleText.trim()
        val line = trimmed.ifEmpty {
            "Hi, I'm ${voice.displayName}. Ready to voice your next Vydra video completely offline."
        }
        val key = "${tier.id}_${voice.id}_${(pace * 100).toInt()}_${pitchStep}_${line.hashCode()}"
        val outFile = File(cacheDir, "kokoro_preview_$key.wav")
        if (outFile.isFile && outFile.length() > 44L) {
            val totalChunks = KokoroAudioPostProcessor.splitTextIntoChunks(line).size.coerceAtLeast(1)
            onChunkProgress(totalChunks, totalChunks)
            return outFile
        }
        return synthesizeToWav(
            text = line,
            voiceId = voice.id,
            pace = pace,
            pitchStep = pitchStep,
            outWavFile = outFile,
            tier = tier,
            cancel = cancel,
            onChunkProgress = onChunkProgress,
        )
    }
}
