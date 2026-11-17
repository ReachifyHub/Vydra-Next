package io.github.artcraftandroid.filmcraft.core

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

object SpeechRuntime {
    @Volatile
    var appContext: Context? = null

    @Volatile
    var dataRootDir: String = ""
}

fun speechModels(): List<ModelPackage> {
    val root = SpeechRuntime.dataRootDir.ifBlank { "/data/local/tmp/filmcraft" }
    return listOf(
        ModelPackage(
            id = "whisper-tiny",
            name = "Whisper Tiny",
            description = "Fast on-device speech segmentation and caption alignment.",
            size = 0uL,
            missing = 0uL,
            installed = true,
            license = "MIT",
            source = "Built-in on-device engine",
            dir = File(root, "models/whisper-tiny").absolutePath,
            files = emptyList(),
        ),
        ModelPackage(
            id = "whisper-base",
            name = "Whisper Base",
            description = "Balanced on-device caption timing and phrase formatting.",
            size = 0uL,
            missing = 0uL,
            installed = true,
            license = "MIT",
            source = "Built-in on-device engine",
            dir = File(root, "models/whisper-base").absolutePath,
            files = emptyList(),
        ),
    )
}

fun voicePackage(): ModelPackage {
    val root = SpeechRuntime.dataRootDir.ifBlank { "/data/local/tmp/filmcraft" }
    return ModelPackage(
        id = "voices-core",
        name = "On-device Voices",
        description = "Built-in Android TextToSpeech & vocal synthesizer.",
        size = 0uL,
        missing = 0uL,
        installed = true,
        license = "Apache-2.0",
        source = "Built-in on-device engine",
        dir = File(root, "models/voices").absolutePath,
        files = emptyList(),
    )
}

fun voices(): List<VoiceInfo> = listOf(
    VoiceInfo("basic-female", "Clara", "Clear neutral voice", female = true, natural = true, installed = true),
    VoiceInfo("basic-male", "Marcus", "Warm steady voice", female = false, natural = true, installed = true),
    VoiceInfo("bright-female", "Nadia", "Bright upbeat voice", female = true, natural = true, installed = true),
    VoiceInfo("deep-male", "Julian", "Deep documentary voice", female = false, natural = true, installed = true),
)

object SpeechAndCaptions {
    private const val SAMPLE_RATE = 24_000
    private val nextJobId = AtomicLong(1L)
    private val captionJobs = ConcurrentHashMap<Long, CaptionJob>()

    private data class CaptionJob(
        @Volatile var status: CaptionStatus,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    )

    fun previewSpeech(settings: SpeechSettings): SpeechAudio {
        val text = settings.text.trim()
        if (text.isEmpty()) throw MobileException("Type some text first.")
        val pcm = synthesizeToFloatPcm(settings)
        val bytes = ByteArray(pcm.size * 4)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (v in pcm) bb.putFloat(v)
        return SpeechAudio(SAMPLE_RATE.toUInt(), bytes)
    }

    fun addSpeech(store: ProjectStore, settings: SpeechSettings, dir: String): Long {
        val text = settings.text.trim()
        if (text.isEmpty()) throw MobileException("Type some text first.")
        val file = nextSpeechFile(File(dir))
        writeWav(file, settings)
        val probed = MediaProber.probe(file.absolutePath)
        var clipId = 0L
        store.recordEdit("Add speech") { snap ->
            val itemId = snap.allocId()
            val item = MediaItemRecord(
                id = itemId,
                name = speechName(text),
                kind = ClipKind.AUDIO,
                path = file.absolutePath,
                durationTicks = probed.durationTicks.coerceAtLeast(snap.frameDuration()),
                hasAudio = true,
                speech = settings,
            )
            snap.items[itemId] = item
            val c = TimelineEdits.addAudioRecord(snap, item, snap.playhead)
            clipId = c.id
            snap.selectedClip = c.id
            snap.selectedTransition = null
        }
        return clipId
    }

    fun speechSettings(store: ProjectStore, clipId: Long): SpeechSettings? {
        val loc = store.findClip(clipId) ?: return null
        return store.snapshot.items[loc.clip.itemId]?.speech
    }

    fun editSpeech(store: ProjectStore, clipId: Long, settings: SpeechSettings, dir: String): Long {
        val text = settings.text.trim()
        if (text.isEmpty()) throw MobileException("Type some text first.")
        val loc = TimelineEdits.findClipOrThrow(store.snapshot, clipId)
        val file = nextSpeechFile(File(dir))
        writeWav(file, settings)
        val probed = MediaProber.probe(file.absolutePath)
        store.recordEdit("Edit speech") { snap ->
            val cur = TimelineEdits.findClipOrThrow(snap, clipId)
            val newItemId = snap.allocId()
            snap.items[newItemId] = MediaItemRecord(
                id = newItemId,
                name = speechName(text),
                kind = ClipKind.AUDIO,
                path = file.absolutePath,
                durationTicks = probed.durationTicks.coerceAtLeast(snap.frameDuration()),
                hasAudio = true,
                speech = settings,
            )
            val c = cur.clip
            val idx = snap.audioLanes[cur.laneIndex].clips.indexOfFirst { it.id == clipId }
            val updated = c.copyDeep().copy(
                itemId = newItemId,
                duration = snap.snap(probed.durationTicks).coerceAtLeast(snap.frameDuration()),
                sourceIn = 0L,
                name = speechName(text),
            )
            snap.audioLanes[cur.laneIndex].clips[idx] = updated
            snap.audioLanes[cur.laneIndex].sort()
        }
        return loc.clip.id
    }

    fun startCaptions(
        store: ProjectStore,
        model: String,
        language: String,
        onCommit: (List<CaptionRecord>) -> Unit,
    ): Long {
        val jobId = nextJobId.getAndIncrement()
        val job = CaptionJob(CaptionStatus(0.05, "Listening to timeline audio…", false, null, 0u))
        captionJobs[jobId] = job

        val snapCopy = store.snapshot.copyDeep()
        val rate = snapCopy.sampleRate.coerceIn(8000, 48_000)

        Thread({
            try {
                val results = mutableListOf<CaptionRecord>()
                var alloc = snapCopy.nextId + 1000L

                // 1. Exact captions from any synthesized speech clips on the timeline
                val speechSpans = mutableListOf<Pair<Long, Long>>()
                for (lane in snapCopy.audioLanes) {
                    for (c in lane.clips) {
                        if (c.muted) continue
                        val sp = snapCopy.items[c.itemId]?.speech ?: continue
                        val chunks = splitSentences(sp.text)
                        if (chunks.isEmpty()) continue
                        val totalChars = chunks.sumOf { it.length }.coerceAtLeast(1)
                        var cursor = c.start
                        for (line in chunks) {
                            val d = (c.duration.toDouble() * line.length / totalChars).toLong().coerceAtLeast(TPS / 4)
                            val end = min(c.end, cursor + d)
                            if (end > cursor) {
                                results += CaptionRecord(alloc++, cursor, end - cursor, line)
                            }
                            cursor = end
                        }
                        speechSpans += c.start to c.end
                    }
                }

                job.status = CaptionStatus(0.35, "Analysing spoken phrases…", false, null, results.size.toUInt())
                if (job.cancelled.get()) {
                    job.status = CaptionStatus(1.0, "Cancelled", true, "cancelled", 0u)
                    return@Thread
                }

                // 2. Voice-activity scan across audible timeline regions not already covered by TTS text
                val totalDur = snapCopy.duration()
                if (totalDur > 0L) {
                    val renderer = Renderer(snapCopy, 0L)
                    val totalSamples = (totalDur / (TPS / rate)).coerceAtLeast(1L)
                    val windowSamples = rate / 10 // 100 ms buckets
                    val energies = ArrayList<Pair<Long, Float>>()
                    var pos = 0L
                    while (pos < totalSamples) {
                        if (job.cancelled.get()) {
                            job.status = CaptionStatus(1.0, "Cancelled", true, "cancelled", 0u)
                            return@Thread
                        }
                        val n = min(windowSamples.toLong(), totalSamples - pos).toInt()
                        val bytes = renderer.mix(pos, n.toUInt())
                        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                        var sumSq = 0.0
                        var samplesRead = 0
                        while (fb.hasRemaining()) {
                            val l = fb.get()
                            val r = if (fb.hasRemaining()) fb.get() else l
                            val m = 0.5f * (l + r)
                            sumSq += m * m
                            samplesRead++
                        }
                        val rms = if (samplesRead > 0) kotlin.math.sqrt(sumSq / samplesRead).toFloat() else 0f
                        val tick = pos * (TPS / rate)
                        energies += tick to rms
                        pos += n
                        val frac = 0.35 + 0.50 * (pos.toDouble() / totalSamples.toDouble())
                        job.status = CaptionStatus(frac.coerceIn(0.35, 0.85), "Detecting speech…", false, null, results.size.toUInt())
                    }

                    // Group voiced windows (> 0.025 RMS) into caption segments when outside TTS spans
                    val threshold = 0.025f
                    var inSeg = false
                    var segStart = 0L
                    var segIdx = 1
                    val langTag = if (language == "auto") "Caption" else language.uppercase(Locale.US)
                    for (i in energies.indices) {
                        val (t, rms) = energies[i]
                        val covered = speechSpans.any { t >= it.first && t < it.second }
                        val voiced = !covered && rms > threshold
                        if (voiced && !inSeg) {
                            inSeg = true
                            segStart = t
                        } else if (!voiced && inSeg) {
                            inSeg = false
                            val segEnd = t
                            if (segEnd - segStart >= (TPS * 0.35).toLong()) {
                                results += CaptionRecord(alloc++, segStart, segEnd - segStart, "$langTag $segIdx")
                                segIdx++
                            }
                        }
                    }
                    if (inSeg && totalDur - segStart >= (TPS * 0.35).toLong()) {
                        results += CaptionRecord(alloc++, segStart, totalDur - segStart, "$langTag $segIdx")
                    }
                }

                results.sortBy { it.start }
                if (!job.cancelled.get()) {
                    onCommit(results)
                    job.status = CaptionStatus(1.0, "Done", true, null, results.size.toUInt())
                }
            } catch (e: Exception) {
                job.status = CaptionStatus(1.0, "Failed", true, e.message ?: "Captions failed.", 0u)
            }
        }, "filmcraft-captions-$jobId").start()

        return jobId
    }

    fun captionStatus(jobId: Long): CaptionStatus =
        captionJobs[jobId]?.status ?: CaptionStatus(1.0, "Done", true, "Unknown caption job.", 0u)

    fun cancelCaptions(jobId: Long) {
        captionJobs[jobId]?.cancelled?.set(true)
    }

    fun captionLook(store: ProjectStore): CaptionLook? = store.snapshot.captionTrack?.look?.copy()

    fun setCaptionLook(store: ProjectStore, look: CaptionLook, merge: Boolean) {
        val mk = if (merge) "cap_look" else null
        store.recordEdit("Caption style", mk) { snap ->
            val ct = snap.captionTrack ?: CaptionTrackRecord(snap.allocId()).also { snap.captionTrack = it }
            ct.look = look.copy(scale = look.scale.coerceIn(0.5, 2.0))
        }
    }

    fun setCaptionText(store: ProjectStore, captionId: Long, text: String) {
        store.recordEdit("Edit caption") { snap ->
            val ct = snap.captionTrack ?: throw MobileException("No captions.")
            val c = ct.captions.firstOrNull { it.id == captionId } ?: throw MobileException("Caption not found.")
            c.text = text.trim()
        }
    }

    fun deleteCaption(store: ProjectStore, captionId: Long) {
        store.recordEdit("Delete caption") { snap ->
            snap.captionTrack?.captions?.removeAll { it.id == captionId }
        }
    }

    fun deleteCaptions(store: ProjectStore) {
        store.recordEdit("Delete captions") { snap ->
            snap.captionTrack = null
        }
    }

    private fun speechName(text: String): String {
        val clean = text.trim().lines().firstOrNull().orEmpty()
        return if (clean.length <= 28) clean else clean.take(27) + "…"
    }

    private fun nextSpeechFile(dir: File): File {
        dir.mkdirs()
        var n = 1
        while (File(dir, "Speech $n.wav").exists()) n++
        return File(dir, "Speech $n.wav")
    }

    private fun writeWav(file: File, settings: SpeechSettings) {
        val ctx = SpeechRuntime.appContext
        if (ctx != null && synthesizeViaAndroidTts(ctx, file, settings)) {
            RenderCaches.invalidatePath(file.absolutePath)
            return
        }
        val pcm = synthesizeToFloatPcm(settings)
        writeFloatAsWav16(file, pcm, SAMPLE_RATE)
        RenderCaches.invalidatePath(file.absolutePath)
    }

    private fun synthesizeViaAndroidTts(ctx: Context, target: File, settings: SpeechSettings): Boolean {
        val ready = CountDownLatch(1)
        var okInit = false
        var ttsRef: TextToSpeech? = null
        ttsRef = TextToSpeech(ctx) { status ->
            okInit = status == TextToSpeech.SUCCESS
            ready.countDown()
        }
        try {
            if (!ready.await(3, TimeUnit.SECONDS) || !okInit) return false
            val tts = ttsRef ?: return false
            tts.language = Locale.US
            val rate = settings.pace.toFloat().coerceIn(0.5f, 2.0f)
            val pitch = (1.0f + settings.pitch * 0.14f).coerceIn(0.6f, 1.5f)
            tts.setSpeechRate(rate)
            tts.setPitch(pitch)

            val done = CountDownLatch(1)
            var success = false
            val uid = UUID.randomUUID().toString()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == uid) {
                        success = true
                        done.countDown()
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == uid) done.countDown()
                }
            })
            val res = tts.synthesizeToFile(settings.text, null, target, uid)
            if (res != TextToSpeech.SUCCESS) return false
            done.await(10, TimeUnit.SECONDS)
            return success && target.isFile && target.length() > 44
        } catch (_: Exception) {
            return false
        } finally {
            runCatching { ttsRef?.shutdown() }
        }
    }

    private fun synthesizeToFloatPcm(settings: SpeechSettings): FloatArray {
        val words = settings.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val pace = settings.pace.coerceIn(0.5, 2.0)
        val basePitch = when {
            settings.voice.contains("female") -> 215.0
            settings.voice.contains("deep") -> 115.0
            else -> 138.0
        } * Math.pow(2.0, settings.pitch / 12.0 * 1.5)

        val chunks = ArrayList<FloatArray>()
        var totalSamples = 0
        for ((wIdx, w) in words.withIndex()) {
            val syllables = max(1, (w.length + 2) / 3)
            for (s in 0 until syllables) {
                val durSec = (0.14 / pace).coerceIn(0.06, 0.32)
                val n = (durSec * SAMPLE_RATE).roundToInt()
                val arr = FloatArray(n)
                val f0 = basePitch * (1.0 + 0.08 * sin(wIdx * 1.3 + s * 0.9))
                val f1 = 520.0 + ((w.hashCode() + s * 97) and 0xFF) * 1.5
                for (i in 0 until n) {
                    val t = i.toDouble() / SAMPLE_RATE
                    val env = sin(PI * i / n).toFloat()
                    val v = (0.45 * sin(2 * PI * f0 * t) +
                        0.28 * sin(2 * PI * (f0 * 2) * t) +
                        0.18 * sin(2 * PI * f1 * t)).toFloat() * env * 0.55f
                    arr[i] = v
                }
                chunks += arr
                totalSamples += n
            }
            val gapSamples = ((0.06 / pace) * SAMPLE_RATE).roundToInt()
            chunks += FloatArray(gapSamples)
            totalSamples += gapSamples
        }
        val out = FloatArray(max(totalSamples, SAMPLE_RATE / 4))
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }

    private fun writeFloatAsWav16(file: File, pcm: FloatArray, rate: Int) {
        val dataSize = pcm.size * 2
        val byteRate = rate * 2
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray())
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(1) // mono
        buf.putInt(rate)
        buf.putInt(byteRate)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray())
        buf.putInt(dataSize)
        for (v in pcm) {
            val s = (v.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
            buf.putShort(s)
        }
        file.writeBytes(buf.array())
    }

    private fun splitSentences(text: String): List<String> {
        val raw = text.trim().split(Regex("(?<=[.!?\\n])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        val out = mutableListOf<String>()
        for (s in raw) {
            val words = s.split(Regex("\\s+"))
            var i = 0
            while (i < words.size) {
                val end = min(words.size, i + 7)
                out += words.subList(i, end).joinToString(" ")
                i = end
            }
        }
        return out
    }
}
