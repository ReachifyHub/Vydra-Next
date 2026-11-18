package boostlyte.vydra.core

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

private data class ModelSpec(
    val id: String,
    val name: String,
    val description: String,
    val license: String,
    val source: String,
    val dir: File,
    val files: List<ModelFile>,
)

fun speechModels(): List<ModelPackage> {
    val root = SpeechRuntime.dataRootDir.ifBlank {
        SpeechRuntime.appContext?.filesDir?.absolutePath ?: "/data/local/tmp/vydra"
    }
    val specs = listOf(
        ModelSpec(
            id = "whisper-base",
            name = "Whisper Base",
            description = "Fast multilingual Whisper speech recognition (INT8 ONNX).",
            license = "MIT",
            source = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base",
            dir = File(root, "models/whisper-base"),
            files = listOf(
                ModelFile(
                    name = "base-encoder.int8.onnx",
                    url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base/resolve/main/base-encoder.int8.onnx",
                    sha256 = "0b8fb1304b6109976038efff5ace81720e00386f3ff6b54ee8c75291ca0a1e11",
                    size = 29_120_534uL,
                ),
                ModelFile(
                    name = "base-decoder.int8.onnx",
                    url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base/resolve/main/base-decoder.int8.onnx",
                    sha256 = "9759d217388a01b3a4c7c15533201067b48ae819c4daafc8624e64b9409dc02d",
                    size = 130_672_026uL,
                ),
                ModelFile(
                    name = "base-tokens.txt",
                    url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base/resolve/main/base-tokens.txt",
                    sha256 = "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126",
                    size = 816_730uL,
                ),
            ),
        ),
        ModelSpec(
            id = "whisper-small",
            name = "Whisper Small",
            description = "More accurate multilingual Whisper speech recognition (INT8 ONNX).",
            license = "MIT",
            source = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small",
            dir = File(root, "models/whisper-small"),
            files = listOf(
                ModelFile(
                    name = "small-encoder.int8.onnx",
                    url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/main/small-encoder.int8.onnx",
                    sha256 = "9989b77cc1d7e20c204a9e2d699a8da11c2563dd711711b12d03b085883ee293",
                    size = 112_442_229uL,
                ),
                ModelFile(
                    name = "small-decoder.int8.onnx",
                    url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/main/small-decoder.int8.onnx",
                    sha256 = "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee",
                    size = 262_226_114uL,
                ),
                ModelFile(
                    name = "small-tokens.txt",
                    url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/main/small-tokens.txt",
                    sha256 = "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126",
                    size = 816_730uL,
                ),
            ),
        ),
    )
    return specs.map { spec ->
        val total = spec.files.sumOf { it.size }
        val missing = spec.files.sumOf { f ->
            val target = File(spec.dir, f.name)
            if (target.isFile && target.length() == f.size.toLong()) 0uL else f.size
        }
        ModelPackage(
            id = spec.id,
            name = spec.name,
            description = spec.description,
            size = total,
            missing = missing,
            installed = missing == 0uL,
            license = spec.license,
            source = spec.source,
            dir = spec.dir.absolutePath,
            files = spec.files,
        )
    }
}

fun voicePackage(): ModelPackage {
    val root = SpeechRuntime.dataRootDir.ifBlank { "/data/local/tmp/vydra" }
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
        val pkg = speechModels().firstOrNull { it.id == model }
            ?: throw MobileException("Unknown speech model: $model")
        if (!pkg.installed) {
            throw MobileException("Download ${pkg.name} first.")
        }

        val jobId = nextJobId.getAndIncrement()
        val job = CaptionJob(CaptionStatus(0.04, "Loading ${pkg.name}…", false, null, 0u))
        captionJobs[jobId] = job

        val snapCopy = store.snapshot.copyDeep()
        val rate = snapCopy.sampleRate.coerceIn(8000, 48_000)

        Thread({
            var whisper: WhisperEngine? = null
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

                if (job.cancelled.get()) {
                    job.status = CaptionStatus(1.0, "Cancelled", true, "cancelled", 0u)
                    return@Thread
                }

                val totalDur = snapCopy.duration()
                val hasExternalAudio = totalDur > 0L && hasNonSpeechAudio(snapCopy)
                if (totalDur > 0L && hasExternalAudio) {
                    job.status = CaptionStatus(0.08, "Listening to timeline audio…", false, null, results.size.toUInt())
                    val renderer = Renderer(snapCopy, 0L)
                    val ticksPerSample = (TPS / rate).coerceAtLeast(1L)
                    val totalSamples = (totalDur / ticksPerSample).coerceAtLeast(1L)
                    val bucketSamples = rate / 10 // 100 ms buckets for pause-aware windowing
                    val bucketRms = ArrayList<Float>((totalSamples / bucketSamples).toInt() + 2)

                    var pos = 0L
                    while (pos < totalSamples) {
                        if (job.cancelled.get()) {
                            job.status = CaptionStatus(1.0, "Cancelled", true, "cancelled", 0u)
                            return@Thread
                        }
                        val n = min(bucketSamples.toLong(), totalSamples - pos).toInt()
                        val bytes = renderer.mix(pos, n.toUInt())
                        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                        var sumSq = 0.0
                        var count = 0
                        while (fb.hasRemaining()) {
                            val l = fb.get()
                            val r = if (fb.hasRemaining()) fb.get() else l
                            val m = 0.5f * (l + r)
                            sumSq += m * m
                            count++
                        }
                        val rms = if (count > 0) kotlin.math.sqrt(sumSq / count).toFloat() else 0f
                        val bucketStartTick = pos * ticksPerSample
                        val coveredByTts = speechSpans.any { bucketStartTick >= it.first && bucketStartTick < it.second }
                        bucketRms += if (coveredByTts) 0f else rms
                        pos += n
                        val frac = 0.08 + 0.14 * (pos.toDouble() / totalSamples.toDouble())
                        job.status = CaptionStatus(frac.coerceIn(0.08, 0.22), "Scanning audio…", false, null, results.size.toUInt())
                    }

                    // Group voiced audio into <=28s Whisper windows preferring quiet gaps between phrases
                    val windows = buildVoicedWindows(bucketRms, rate, bucketSamples, totalSamples)
                    if (windows.isNotEmpty()) {
                        job.status = CaptionStatus(0.24, "Starting ${pkg.name}…", false, null, results.size.toUInt())
                        whisper = WhisperEngine.open(pkg.id, File(pkg.dir))
                        for ((wIdx, win) in windows.withIndex()) {
                            if (job.cancelled.get()) {
                                job.status = CaptionStatus(1.0, "Cancelled", true, "cancelled", 0u)
                                return@Thread
                            }
                            val stage = if (windows.size == 1) {
                                "Transcribing speech…"
                            } else {
                                "Transcribing speech (${wIdx + 1}/${windows.size})…"
                            }
                            val frac = 0.25 + 0.72 * (wIdx.toDouble() / windows.size.toDouble())
                            job.status = CaptionStatus(frac.coerceIn(0.25, 0.97), stage, false, null, results.size.toUInt())

                            var subStart = win.first
                            var passes = 0
                            var emptyHops = 0
                            while (subStart < win.second - rate / 4 && passes < 24) {
                                if (job.cancelled.get()) {
                                    job.status = CaptionStatus(1.0, "Cancelled", true, "cancelled", 0u)
                                    return@Thread
                                }
                                passes++
                                val subEnd = min(win.second, subStart + 28L * rate)
                                val stereo = mixRangeStereo(renderer, subStart, subEnd - subStart, rate)
                                val frames = stereo.size / 2
                                if (frames <= 0) break
                                val mono16k = WhisperFeatureExtractor.stereoToMono16k(stereo, frames, rate)

                                val segments = whisper.transcribeWindow(
                                    mono16k = mono16k,
                                    language = language,
                                    isCancelled = { job.cancelled.get() },
                                )
                                val subStartSec = subStart.toDouble() / rate.toDouble()
                                if (segments.isEmpty()) {
                                    // If a long voiced block returned empty early, hop past the quiet lead-in once or twice.
                                    if (emptyHops < 3 && win.second - subStart > 4L * rate) {
                                        val nextVoiced = nextVoicedSample(bucketRms, bucketSamples, subStart + 2L * rate, win.second, 0.003f)
                                        if (nextVoiced != null && nextVoiced > subStart) {
                                            emptyHops++
                                            subStart = nextVoiced
                                            continue
                                        }
                                    }
                                    break
                                }

                                var lastSegEndSec = 0.0
                                for (seg in segments) {
                                    if (seg.endSec > lastSegEndSec) lastSegEndSec = seg.endSec
                                    val lines = splitSentences(seg.text)
                                    if (lines.isEmpty()) continue
                                    val totalChars = lines.sumOf { it.length }.coerceAtLeast(1)
                                    val segStartTick = ((subStartSec + seg.startSec) * TPS).toLong().coerceIn(0L, totalDur)
                                    val segEndTick = ((subStartSec + seg.endSec) * TPS).toLong().coerceIn(segStartTick + TPS / 5, totalDur)
                                    val segDurTick = segEndTick - segStartTick
                                    var cursor = segStartTick
                                    for ((lIdx, line) in lines.withIndex()) {
                                        val lineEnd = if (lIdx == lines.lastIndex) {
                                            segEndTick
                                        } else {
                                            val d = (segDurTick.toDouble() * line.length / totalChars).toLong().coerceAtLeast(TPS / 4)
                                            min(segEndTick, cursor + d)
                                        }
                                        if (lineEnd > cursor) {
                                            val overlapsTts = speechSpans.any { cursor < it.second && lineEnd > it.first }
                                            if (!overlapsTts) {
                                                results += CaptionRecord(alloc++, cursor, lineEnd - cursor, line)
                                            }
                                        }
                                        cursor = lineEnd
                                    }
                                }

                                // If Whisper emitted <|endoftext|> well before the end of the voiced window,
                                // advance to the end of its last transcribed timestamp and continue.
                                val consumedSamples = (lastSegEndSec * rate).toLong().coerceAtLeast((rate / 2).toLong())
                                val nextCursor = subStart + consumedSamples
                                if (nextCursor >= win.second - rate) break
                                val remVoiced = nextVoicedSample(bucketRms, bucketSamples, nextCursor, win.second, 0.003f) ?: break
                                subStart = max(nextCursor, remVoiced - (rate / 5))
                            }
                        }
                    }
                }

                results.sortBy { it.start }
                if (!job.cancelled.get()) {
                    onCommit(results)
                    job.status = CaptionStatus(1.0, "Done", true, null, results.size.toUInt())
                }
            } catch (e: Exception) {
                job.status = CaptionStatus(1.0, "Failed", true, e.message ?: "Captions failed.", 0u)
            } finally {
                runCatching { whisper?.close() }
            }
        }, "vydra-captions-$jobId").start()

        return jobId
    }

    private fun hasNonSpeechAudio(snap: ProjectSnapshot): Boolean {
        for (lane in snap.videoLanes) {
            for (c in lane.clips) {
                if (!c.muted && c.volume > 0.0 && snap.items[c.itemId]?.hasAudio == true) return true
            }
        }
        for (lane in snap.audioLanes) {
            for (c in lane.clips) {
                if (!c.muted && c.volume > 0.0 && snap.items[c.itemId]?.speech == null) return true
            }
        }
        return false
    }

    private fun mixRangeStereo(
        renderer: Renderer,
        startSample: Long,
        totalSamples: Long,
        rate: Int,
    ): FloatArray {
        val total = totalSamples.coerceIn(0L, 30L * rate).toInt()
        if (total == 0) return FloatArray(0)
        val out = FloatArray(total * 2)
        val chunkLimit = (4L * rate).toInt().coerceAtLeast(8192)
        var offset = 0
        while (offset < total) {
            val n = min(chunkLimit, total - offset)
            val bytes = renderer.mix(startSample + offset, n.toUInt())
            val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val avail = min(n * 2, fb.remaining())
            fb.get(out, offset * 2, avail)
            offset += n
        }
        return out
    }

    private fun nextVoicedSample(
        bucketRms: List<Float>,
        bucketSamples: Int,
        fromSample: Long,
        untilSample: Long,
        threshold: Float,
    ): Long? {
        val startBucket = (fromSample / bucketSamples).toInt().coerceAtLeast(0)
        val endBucket = min(bucketRms.size, ((untilSample + bucketSamples - 1) / bucketSamples).toInt())
        for (b in startBucket until endBucket) {
            if (bucketRms[b] > threshold) {
                return max(fromSample, b.toLong() * bucketSamples)
            }
        }
        return null
    }

    internal fun buildVoicedWindows(
        bucketRms: List<Float>,
        rate: Int,
        bucketSamples: Int,
        totalSamples: Long,
    ): List<Pair<Long, Long>> {
        if (bucketRms.isEmpty()) return emptyList()
        val threshold = 0.003f
        val maxWindowBuckets = 280 // 28.0 seconds at 100ms buckets
        val padBuckets = 3         // 300ms context padding before/after speech
        val windows = mutableListOf<Pair<Long, Long>>()

        var i = 0
        while (i < bucketRms.size) {
            if (bucketRms[i] <= threshold) {
                i++
                continue
            }
            val startBucket = max(0, i - padBuckets)
            var endBucket = min(bucketRms.size, i + 1)
            var silenceRun = 0
            var j = i + 1
            while (j < bucketRms.size) {
                if (bucketRms[j] > threshold) {
                    endBucket = min(bucketRms.size, j + 1 + padBuckets)
                    silenceRun = 0
                } else {
                    silenceRun++
                    // Close window cleanly after >= 1.4s of silence
                    if (silenceRun >= 14) break
                }
                if (j - startBucket >= maxWindowBuckets) {
                    // Find quietest point inside the last 6 seconds to avoid splitting mid-word
                    val searchFrom = max(startBucket + 180, j - 60)
                    var bestSplit = j
                    var bestRms = Float.MAX_VALUE
                    for (k in searchFrom..j) {
                        if (bucketRms[k] < bestRms) {
                            bestRms = bucketRms[k]
                            bestSplit = k
                        }
                    }
                    endBucket = bestSplit + 1
                    break
                }
                j++
            }
            val startSample = startBucket.toLong() * bucketSamples
            val endSample = min(totalSamples, endBucket.toLong() * bucketSamples)
            if (endSample - startSample >= rate / 4) {
                windows += startSample to endSample
            }
            i = max(i + 1, endBucket)
        }
        return windows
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
