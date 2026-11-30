package boostlyte.vydra.core

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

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

object KokoroModelFiles {
    const val FAST_MODEL_ID = "kokoro-int8-en-v0_19"
    const val MODEL_ID = FAST_MODEL_ID
    const val QUALITY_MODEL_ID = "kokoro-multi-lang-v1_0"

    const val FAST_ARCHIVE_NAME = "kokoro-int8-en-v0_19.tar.bz2"
    const val FAST_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-en-v0_19.tar.bz2"
    const val FAST_ARCHIVE_SHA256 =
        "c9f0dd393615805b0bab050c340834d5e684e732aec91c0e860cd30e982c08bd"
    const val FAST_ARCHIVE_APPROX_SIZE_BYTES = 108_000_000uL

    const val QUALITY_ARCHIVE_NAME = "kokoro-multi-lang-v1_0.tar.bz2"
    const val QUALITY_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-multi-lang-v1_0.tar.bz2"
    const val QUALITY_ARCHIVE_SHA256 =
        "c133d26353d776da730870dac7da07dbfc9a5e3bc80cc5e8e83ab6e823be7046," +
            "60703707bc05ccd48d60e1eb723f38b07d6e474795a0b6a588d7220400e0f7a4"
    const val QUALITY_ARCHIVE_APPROX_SIZE_BYTES = 349_000_000uL

    const val MARKER_FILE = ".extracted"

    val ALL_MODEL_IDS = setOf(FAST_MODEL_ID, QUALITY_MODEL_ID)

    fun resolveModelDir(pkgDir: File): File? {
        val dirName = pkgDir.name
        val candidates = listOf(
            pkgDir,
            File(pkgDir, dirName),
            File(pkgDir, FAST_MODEL_ID),
            File(pkgDir, QUALITY_MODEL_ID),
        ).distinctBy { it.absolutePath }
        for (dir in candidates) {
            val hasModel = File(dir, "model.int8.onnx").isFile || File(dir, "model.onnx").isFile
            val hasVoices = File(dir, "voices.bin").isFile
            val hasTokens = File(dir, "tokens.txt").isFile
            val hasEspeak = File(dir, "espeak-ng-data").isDirectory
            if (hasModel && hasVoices && hasTokens && hasEspeak) return dir
        }
        return null
    }

    fun resolveOnnxFile(modelDir: File): File? =
        File(modelDir, "model.int8.onnx").takeIf { it.isFile }
            ?: File(modelDir, "model.onnx").takeIf { it.isFile }

    fun resolveLexiconPaths(modelDir: File): String {
        val lexicons = listOf("lexicon-us-en.txt", "lexicon-gb-en.txt")
            .map { File(modelDir, it) }
            .filter { it.isFile }
            .map { it.absolutePath }
        return lexicons.joinToString(",")
    }

    fun isInstalled(pkgDir: File): Boolean =
        File(pkgDir, MARKER_FILE).isFile && resolveModelDir(pkgDir) != null

    fun directorySizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}

fun kokoroModels(): List<ModelPackage> {
    val root = SpeechRuntime.dataRootDir.ifBlank {
        SpeechRuntime.appContext?.filesDir?.absolutePath ?: "/data/local/tmp/vydra"
    }
    data class KokoroSpec(
        val id: String,
        val name: String,
        val description: String,
        val archiveName: String,
        val url: String,
        val sha256: String,
        val size: ULong,
    )
    val specs = listOf(
        KokoroSpec(
            id = KokoroModelFiles.FAST_MODEL_ID,
            name = "Kokoro Fast (INT8 v0.19)",
            description = "11 natural English voices (~103 MB). Fast & memory-safe on 2GB RAM devices.",
            archiveName = KokoroModelFiles.FAST_ARCHIVE_NAME,
            url = KokoroModelFiles.FAST_ARCHIVE_URL,
            sha256 = KokoroModelFiles.FAST_ARCHIVE_SHA256,
            size = KokoroModelFiles.FAST_ARCHIVE_APPROX_SIZE_BYTES,
        ),
        KokoroSpec(
            id = KokoroModelFiles.QUALITY_MODEL_ID,
            name = "Kokoro Studio Pro (FP32 v1.0)",
            description = "28 studio US/UK voices + pronunciation lexicons (~349 MB). Best YouTube quality.",
            archiveName = KokoroModelFiles.QUALITY_ARCHIVE_NAME,
            url = KokoroModelFiles.QUALITY_ARCHIVE_URL,
            sha256 = KokoroModelFiles.QUALITY_ARCHIVE_SHA256,
            size = KokoroModelFiles.QUALITY_ARCHIVE_APPROX_SIZE_BYTES,
        ),
    )
    return specs.map { spec ->
        val dir = File(root, "models/${spec.id}")
        val files = listOf(
            ModelFile(
                name = spec.archiveName,
                url = spec.url,
                sha256 = spec.sha256,
                size = spec.size,
                extract = true,
            ),
        )
        val installed = KokoroModelFiles.isInstalled(dir)
        val total = files.sumOf { it.size }
        ModelPackage(
            id = spec.id,
            name = spec.name,
            description = spec.description,
            size = total,
            missing = if (installed) 0uL else total,
            installed = installed,
            license = "Apache-2.0",
            source = "https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models",
            dir = dir.absolutePath,
            files = files,
        )
    }
}

object SpeechAndCaptions {
    fun addSpeechFile(store: ProjectStore, filePath: String, settings: SpeechSettings): Long {
        val text = settings.text.trim()
        if (text.isEmpty()) throw MobileException("Type some text first.")
        val file = File(filePath)
        if (!file.isFile || file.length() == 0L) throw MobileException("Generated speech file could not be read.")
        RenderCaches.invalidatePath(file.absolutePath)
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

    fun editSpeechFile(store: ProjectStore, clipId: Long, filePath: String, settings: SpeechSettings): Long {
        val text = settings.text.trim()
        if (text.isEmpty()) throw MobileException("Type some text first.")
        val file = File(filePath)
        if (!file.isFile || file.length() == 0L) throw MobileException("Generated speech file could not be read.")
        RenderCaches.invalidatePath(file.absolutePath)
        val loc = TimelineEdits.findClipOrThrow(store.snapshot, clipId)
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

    data class PreparedCaptionAudio(
        val uploadPathOrUri: String,
        val durationSeconds: Double,
        val audioAssetId: String,
        val shouldDeleteUploadFile: Boolean = true,
        val mimeHint: String? = null,
    )

    private val DIRECT_UPLOAD_COMPRESSED_EXTS = setOf(
        "mp3", "m4a", "mp4", "aac", "ogg", "opus", "webm", "flac", "3gp", "3gpp",
    )

    fun prepareTimelineAudioForCaptions(
        store: ProjectStore,
        projectId: String,
        outWavFile: File,
        forceWav: Boolean = false,
    ): PreparedCaptionAudio {
        val snapCopy = store.snapshot.copyDeep()
        val audibleClips = mutableListOf<ClipRecord>()
        for (lane in snapCopy.videoLanes) {
            for (c in lane.clips) {
                val item = snapCopy.items[c.itemId]
                if (!c.muted && c.volume > 0.0 && c.kind == ClipKind.VIDEO && item?.hasAudio == true && item.path.isNotEmpty()) {
                    audibleClips += c
                }
            }
        }
        for (lane in snapCopy.audioLanes) {
            for (c in lane.clips) {
                val item = snapCopy.items[c.itemId]
                if (!c.muted && c.volume > 0.0 && item != null && item.path.isNotEmpty()) {
                    audibleClips += c
                }
            }
        }
        if (audibleClips.isEmpty()) {
            throw MobileException("Add voiceover or audio to the timeline first.")
        }
        val audibleEndTicks = audibleClips.maxOfOrNull { it.end } ?: 0L
        if (audibleEndTicks <= 0L) {
            throw MobileException("Add voiceover or audio to the timeline first.")
        }

        val assetId = if (audibleClips.map { it.itemId }.distinct().size == 1) {
            audibleClips.first().itemId.toString()
        } else {
            "timeline_${projectId.ifBlank { "default" }}"
        }
        val durationSec = audibleEndTicks.toDouble() / TPS.toDouble()

        // Fast-path: if there is a single unedited, un-trimmed, un-offset audio clip in a bucket-supported format,
        // upload the source audio directly (preserving .m4a / .mp3 / .wav / content:// URI handling).
        if (!forceWav && audibleClips.size == 1) {
            val c = audibleClips[0]
            val item = snapCopy.items[c.itemId]
            val frameTol = snapCopy.frameDuration().coerceAtLeast(1L) * 2L
            val isUneditedSingleClip = c.kind == ClipKind.AUDIO &&
                item != null &&
                c.start <= frameTol &&
                c.sourceIn == 0L &&
                kotlin.math.abs(c.speed - 1.0) < 0.01 &&
                c.speedCurve.isEmpty() &&
                c.denoise <= 0.005 &&
                !c.audioEffect.isActive &&
                c.fadeIn == 0L &&
                c.fadeOut == 0L &&
                (item.durationTicks <= 0L || c.duration >= item.durationTicks - frameTol)
            if (isUneditedSingleClip && item != null) {
                val path = item.path.trim()
                if (path.startsWith("content://", ignoreCase = true)) {
                    return PreparedCaptionAudio(
                        uploadPathOrUri = path,
                        durationSeconds = durationSec,
                        audioAssetId = assetId,
                        shouldDeleteUploadFile = false,
                    )
                }
                val srcFile = File(path)
                val ext = srcFile.extension.lowercase()
                val sizeBytes = if (srcFile.isFile) srcFile.length() else 0L
                val canUploadDirect = srcFile.isFile && srcFile.canRead() && sizeBytes > 0L && (
                    (ext in DIRECT_UPLOAD_COMPRESSED_EXTS && sizeBytes <= 45L * 1024L * 1024L) ||
                        (ext == "wav" && sizeBytes <= 20L * 1024L * 1024L)
                    )
                if (canUploadDirect) {
                    return PreparedCaptionAudio(
                        uploadPathOrUri = srcFile.absolutePath,
                        durationSeconds = durationSec,
                        audioAssetId = assetId,
                        shouldDeleteUploadFile = false,
                    )
                }
            }
        }

        val targetRate = 16_000
        snapCopy.sampleRate = targetRate
        val renderer = Renderer(snapCopy, 0L)
        val ticksPerSample = (TPS / targetRate).coerceAtLeast(1L)
        val totalSamples = ((audibleEndTicks + ticksPerSample - 1L) / ticksPerSample).coerceAtLeast(1L)

        outWavFile.parentFile?.mkdirs()
        val maxAbs = writeMonoPcm16Wav(
            renderer = renderer,
            sampleRate = targetRate,
            totalSamples = totalSamples,
            outFile = outWavFile,
        )
        if (maxAbs < 1e-5f || !outWavFile.isFile || outWavFile.length() <= 44L) {
            runCatching { outWavFile.delete() }
            throw MobileException("No audible speech or sound was found on the timeline.")
        }

        return PreparedCaptionAudio(
            uploadPathOrUri = outWavFile.absolutePath,
            durationSeconds = durationSec,
            audioAssetId = assetId,
            shouldDeleteUploadFile = true,
            mimeHint = "audio/wav",
        )
    }

    internal fun writeMonoPcm16Wav(
        renderer: Renderer,
        sampleRate: Int,
        totalSamples: Long,
        outFile: File,
    ): Float {
        val dataByteSize = (totalSamples * 2L).coerceAtMost(0x7FFF_FF00L)
        val clampedSamples = dataByteSize / 2L
        var peakAbs = 0f

        outFile.outputStream().buffered(65536).use { rawOut ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt((36L + dataByteSize).toInt())
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16) // PCM fmt chunk size
            header.putShort(1) // PCM format
            header.putShort(1) // mono
            header.putInt(sampleRate)
            header.putInt(sampleRate * 2) // byteRate = sampleRate * channels * 2
            header.putShort(2) // blockAlign
            header.putShort(16) // bitsPerSample
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataByteSize.toInt())
            rawOut.write(header.array())

            val chunkFrames = (sampleRate * 4).toLong().coerceAtLeast(8192L)
            val pcmBytes = ByteArray((chunkFrames * 2L).toInt())
            var pos = 0L
            while (pos < clampedSamples) {
                val n = min(chunkFrames, clampedSamples - pos).toInt()
                val stereoBytes = renderer.mix(pos, n.toUInt())
                val fb = ByteBuffer.wrap(stereoBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                var bi = 0
                for (i in 0 until n) {
                    val l = if (fb.hasRemaining()) fb.get() else 0f
                    val r = if (fb.hasRemaining()) fb.get() else l
                    val mono = (0.5f * (l + r)).coerceIn(-1f, 1f)
                    val a = kotlin.math.abs(mono)
                    if (a > peakAbs) peakAbs = a
                    val s = (mono * 32767f).toInt().coerceIn(-32768, 32767)
                    pcmBytes[bi++] = (s and 0xFF).toByte()
                    pcmBytes[bi++] = ((s ushr 8) and 0xFF).toByte()
                }
                rawOut.write(pcmBytes, 0, n * 2)
                pos += n
            }
        }
        return peakAbs
    }

    fun applyOnlineCaptions(store: ProjectStore, transcript: TranscriptData): Int {
        var count = 0
        store.recordEdit("Captions") { snap ->
            val records = buildCaptionRecordsFromTranscript(transcript, snap)
            val look = snap.captionTrack?.look ?: CaptionLook(1.0, CaptionPosition.BOTTOM, false)
            val trackId = snap.captionTrack?.id ?: snap.allocId()
            snap.captionTrack = CaptionTrackRecord(
                id = trackId,
                look = look,
                captions = records.toMutableList(),
                transcript = transcript,
            )
            count = records.size
        }
        return count
    }

    fun buildCaptionRecordsFromTranscript(
        transcript: TranscriptData,
        snap: ProjectSnapshot,
    ): List<CaptionRecord> {
        val minDur = (TPS / 5).coerceAtLeast(snap.frameDuration())
        val out = mutableListOf<CaptionRecord>()
        var lastEnd = 0L

        for (seg in transcript.segments) {
            val words = seg.words
            if (words.isNotEmpty()) {
                val chunk = mutableListOf<TranscriptWord>()
                fun flushChunk() {
                    if (chunk.isEmpty()) return
                    val text = chunk.joinToString(" ") { it.word }.trim()
                    if (text.isNotEmpty()) {
                        val rawStart = snap.snapNearest((chunk.first().startSec * TPS).toLong()).coerceAtLeast(lastEnd)
                        val rawEnd = snap.snapNearest((chunk.last().endSec * TPS).toLong()).coerceAtLeast(rawStart + minDur)
                        out += CaptionRecord(
                            id = snap.allocId(),
                            start = rawStart,
                            duration = rawEnd - rawStart,
                            text = text,
                        )
                        lastEnd = rawEnd
                    }
                    chunk.clear()
                }

                for (w in words) {
                    chunk += w
                    val spanSec = w.endSec - chunk.first().startSec
                    val lastChar = w.word.trim().lastOrNull()
                    val sentenceBreak = lastChar == '.' || lastChar == '!' || lastChar == '?'
                    val clauseBreak = (lastChar == ',' || lastChar == ';' || lastChar == ':') && chunk.size >= 4
                    if (chunk.size >= 7 || sentenceBreak || clauseBreak || (spanSec >= 3.2 && chunk.size >= 2)) {
                        flushChunk()
                    }
                }
                flushChunk()
            } else if (seg.text.isNotBlank()) {
                val lines = splitSentences(seg.text)
                if (lines.isEmpty()) continue
                val totalChars = lines.sumOf { it.length }.coerceAtLeast(1)
                val segStart = snap.snapNearest((seg.startSec * TPS).toLong()).coerceAtLeast(lastEnd)
                val segEnd = snap.snapNearest((seg.endSec * TPS).toLong()).coerceAtLeast(segStart + minDur)
                val segDur = segEnd - segStart
                var cursor = segStart
                for ((idx, line) in lines.withIndex()) {
                    val end = if (idx == lines.lastIndex) {
                        segEnd
                    } else {
                        val d = (segDur.toDouble() * line.length / totalChars).toLong().coerceAtLeast(minDur)
                        min(segEnd, cursor + d)
                    }
                    if (end > cursor) {
                        out += CaptionRecord(snap.allocId(), cursor, end - cursor, line)
                        lastEnd = end
                    }
                    cursor = end
                }
            }
        }

        out.sortBy { it.start }
        return out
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
