package boostlyte.vydra.core

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class MediaKind { VIDEO, IMAGE, AUDIO }

data class ProbedMedia(
    val kind: MediaKind,
    val name: String,
    val path: String,
    val durationTicks: Long,
    val width: Int,
    val height: Int,
    val hasAudio: Boolean,
)

data class DecodedAudio(
    val sampleRate: Int,
    val channels: Int,
    val samples: FloatArray, // interleaved stereo (2 channels)
) {
    val frameCount: Int get() = samples.size / 2
}

/**
 * Thread-safe pool of [MediaMetadataRetriever] instances that defers native `release()`
 * until all concurrent callers holding a retriever finish.
 */
internal class RetrieverPool(@Volatile var maxSize: Int = 5) {
    private class Entry(val retriever: MediaMetadataRetriever) {
        var activeUses = 0
        var retired = false
    }

    private val map = LinkedHashMap<String, Entry>()

    fun <T> withRetriever(path: String, block: (MediaMetadataRetriever) -> T): T? {
        val entry = synchronized(map) {
            val existing = map[path]
            if (existing != null) {
                existing.activeUses++
                existing
            } else {
                val created = MediaMetadataRetriever()
                try {
                    created.setDataSource(path)
                } catch (_: Throwable) {
                    runCatching { created.release() }
                    return null
                }
                val e = Entry(created).apply { activeUses = 1 }
                map[path] = e
                while (map.size > maxSize.coerceAtLeast(1)) {
                    val firstKey = map.keys.firstOrNull() ?: break
                    map.remove(firstKey)?.let { victim ->
                        victim.retired = true
                        if (victim.activeUses <= 0) runCatching { victim.retriever.release() }
                    }
                }
                e
            }
        }
        try {
            return synchronized(entry.retriever) {
                runCatching { block(entry.retriever) }.getOrNull()
            }
        } finally {
            val shouldRelease = synchronized(map) {
                entry.activeUses--
                entry.retired && entry.activeUses <= 0
            }
            if (shouldRelease) {
                runCatching { entry.retriever.release() }
            }
        }
    }

    fun releaseAll() {
        val immediate = synchronized(map) {
            val ready = ArrayList<MediaMetadataRetriever>()
            for (e in map.values) {
                e.retired = true
                if (e.activeUses <= 0) ready += e.retriever
            }
            map.clear()
            ready
        }
        immediate.forEach { runCatching { it.release() } }
    }
}

internal data class MemoryProfile(
    val isLowRam: Boolean,
    val stillsCacheBytes: Int,
    val videoFramesCacheBytes: Int,
    val mediaCacheBytes: Int,
    val maxAudioStreams: Int,
    val maxVideoStreams: Int,
    val maxRetrievers: Int,
    val audioChunksPerStream: Int,
    val maxPeakBuckets: Int,
)

object RenderCaches {
    @Volatile
    internal var memoryProfile: MemoryProfile = memoryProfileFor(isLowRamFlag = false, totalRamBytes = 0L)
        private set

    internal fun memoryProfileFor(isLowRamFlag: Boolean, totalRamBytes: Long): MemoryProfile {
        val lowRam = isLowRamFlag || (totalRamBytes in 1L..3_800_000_000L)
        return if (lowRam) {
            MemoryProfile(
                isLowRam = true,
                stillsCacheBytes = 8 * 1024 * 1024,
                videoFramesCacheBytes = 10 * 1024 * 1024,
                mediaCacheBytes = 4 * 1024 * 1024,
                maxAudioStreams = 3,
                maxVideoStreams = 2,
                maxRetrievers = 2,
                audioChunksPerStream = 3,
                maxPeakBuckets = 16_384,
            )
        } else {
            MemoryProfile(
                isLowRam = false,
                stillsCacheBytes = 24 * 1024 * 1024,
                videoFramesCacheBytes = 32 * 1024 * 1024,
                mediaCacheBytes = 12 * 1024 * 1024,
                maxAudioStreams = 10,
                maxVideoStreams = 4,
                maxRetrievers = 5,
                audioChunksPerStream = 6,
                maxPeakBuckets = 32_768,
            )
        }
    }

    fun configureForDevice(context: Context) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(mi) }
        val profile = memoryProfileFor(am?.isLowRamDevice == true, mi.totalMem)
        memoryProfile = profile
        stills.resize(profile.stillsCacheBytes)
        videoFrames.resize(profile.videoFramesCacheBytes)
        retrievers.maxSize = profile.maxRetrievers
    }

    internal fun isLowRamDevice(): Boolean = memoryProfile.isLowRam

    internal fun maxPeakBuckets(): Int = memoryProfile.maxPeakBuckets

    internal fun mediaCacheLimitBytes(): Int = memoryProfile.mediaCacheBytes

    internal fun rescaleFrameIndex(frameIdx: Long, oldRate: Int, newRate: Int): Long {
        val safeOld = oldRate.coerceAtLeast(8000)
        val safeNew = newRate.coerceAtLeast(8000)
        if (safeOld == safeNew || frameIdx <= 0L) return frameIdx.coerceAtLeast(0L)
        return (frameIdx.toDouble() * safeNew.toDouble() / safeOld.toDouble()).roundToLong().coerceAtLeast(0L)
    }

    private val stills = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val videoFrames = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val retrievers = RetrieverPool(maxSize = 5)
    private val audioStreams = LinkedHashMap<String, StreamingAudioSource>(16, 0.75f, true)
    private val videoStreams = LinkedHashMap<String, StreamingVideoSource>(8, 0.75f, true)

    fun trimAll() {
        stills.evictAll()
        videoFrames.evictAll()
        retrievers.releaseAll()
        val audioToClose = synchronized(audioStreams) {
            val list = audioStreams.values.toList()
            audioStreams.clear()
            list
        }
        audioToClose.forEach { runCatching { it.close() } }
        val videoToClose = synchronized(videoStreams) {
            val list = videoStreams.values.toList()
            videoStreams.clear()
            list
        }
        videoToClose.forEach { runCatching { it.close() } }
    }

    fun trimForForegroundPressure() {
        stills.evictAll()
        videoFrames.evictAll()
        retrievers.releaseAll()
        val videoToClose = synchronized(videoStreams) {
            val list = videoStreams.values.toList()
            videoStreams.clear()
            list
        }
        videoToClose.forEach { runCatching { it.close() } }
        val cap = memoryProfile.maxAudioStreams.coerceAtLeast(1)
        val excessAudio = synchronized(audioStreams) {
            val evicted = ArrayList<StreamingAudioSource>()
            while (audioStreams.size > cap) {
                val firstKey = audioStreams.keys.firstOrNull() ?: break
                audioStreams.remove(firstKey)?.let { evicted += it }
            }
            evicted
        }
        excessAudio.forEach { runCatching { it.close() } }
    }

    internal fun evictCodecsForAudioSlot() {
        retrievers.releaseAll()
        val videoToClose = synchronized(videoStreams) {
            val list = videoStreams.values.toList()
            videoStreams.clear()
            list
        }
        videoToClose.forEach { runCatching { it.close() } }
        val keep = if (memoryProfile.isLowRam) 1 else 2
        val audioToClose = synchronized(audioStreams) {
            val evicted = ArrayList<StreamingAudioSource>()
            while (audioStreams.size > keep) {
                val firstKey = audioStreams.keys.firstOrNull() ?: break
                audioStreams.remove(firstKey)?.let { evicted += it }
            }
            evicted
        }
        audioToClose.forEach { runCatching { it.close() } }
    }

    fun getStillBitmap(path: String, maxLong: Int): Bitmap? {
        val bucket = maxLong.coerceIn(64, 4096)
        val key = "$path@$bucket"
        stills.get(key)?.let { if (!it.isRecycled) return it }
        if (!File(path).isFile) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        val long = maxOf(opts.outWidth, opts.outHeight)
        while (long / (sample * 2) >= bucket) sample *= 2
        val bmp = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val oriented = applyExifRotation(path, bmp)
        stills.put(key, oriented)
        return oriented
    }

    private fun applyExifRotation(path: String, bmp: Bitmap): Bitmap {
        val rot = runCatching { ExifInterface(path).rotationDegrees }.getOrDefault(0)
        if (rot == 0) return bmp
        val m = android.graphics.Matrix().apply { postRotate(rot.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true).also {
            if (it !== bmp) bmp.recycle()
        }
    }

    internal fun quantizeFrameUs(mediaTimeTicks: Long, stepUs: Long): Long {
        val us = (mediaTimeTicks.toDouble() / TPS * 1_000_000.0).toLong().coerceAtLeast(0L)
        return (us / stepUs) * stepUs
    }

    private fun getVideoSource(path: String): StreamingVideoSource? {
        if (path.isEmpty() || !File(path).isFile) return null
        var evicted: StreamingVideoSource? = null
        val maxVideos = memoryProfile.maxVideoStreams
        val source = synchronized(videoStreams) {
            videoStreams[path]?.let { return@synchronized it }
            val created = StreamingVideoSource(path)
            videoStreams[path] = created
            if (videoStreams.size > maxVideos) {
                val firstKey = videoStreams.keys.first()
                evicted = videoStreams.remove(firstKey)
            }
            created
        }
        evicted?.let { runCatching { it.close() } }
        return source
    }

    fun getVideoFrame(
        path: String,
        mediaTimeTicks: Long,
        maxLong: Int,
        draft: Boolean,
        sequential: Boolean = true,
    ): Bitmap? {
        if (!File(path).isFile) return null
        val us = (mediaTimeTicks.toDouble() / TPS * 1_000_000.0).toLong().coerceAtLeast(0L)
        val stepUs = when {
            sequential -> 16_000L
            draft -> 66_666L
            else -> 33_333L
        }
        val quantizedUs = (us / stepUs) * stepUs
        val bucketSide = maxLong.coerceIn(64, 2160)
        val key = "$path@$quantizedUs@$bucketSide"
        videoFrames.get(key)?.let { if (!it.isRecycled) return it }

        if (sequential) {
            val decoded = getVideoSource(path)?.frameAt(us, bucketSide)
            if (decoded != null) {
                videoFrames.put(key, decoded)
                return decoded
            }
        }

        val opt = if (draft) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST
        val bmp = retrievers.withRetriever(path) { r ->
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val (dw, dh) = if (rot == 90 || rot == 270) h to w else w to h
            if (dw > 0 && dh > 0) {
                val scale = (bucketSide.toFloat() / maxOf(dw, dh)).coerceAtMost(1f)
                val tw = (dw * scale).roundToInt().coerceAtLeast(1)
                val th = (dh * scale).roundToInt().coerceAtLeast(1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    runCatching { r.getScaledFrameAtTime(us, opt, tw, th) }.getOrNull()
                        ?: r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } else {
                    r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { full ->
                        if (scale < 1f) {
                            Bitmap.createScaledBitmap(full, tw, th, true).also { if (it !== full) full.recycle() }
                        } else {
                            full
                        }
                    }
                }
            } else {
                r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        }
        if (bmp != null) {
            videoFrames.put(key, bmp)
        }
        return bmp
    }

    internal fun getAudioSource(path: String, targetRate: Int): StreamingAudioSource? {
        if (path.isEmpty() || !File(path).isFile) return null
        val key = "$path@$targetRate"
        var evicted: StreamingAudioSource? = null
        val maxAudio = memoryProfile.maxAudioStreams
        val chunksPerStream = memoryProfile.audioChunksPerStream
        val source = synchronized(audioStreams) {
            audioStreams[key]?.let { return@synchronized it }
            val created = StreamingAudioSource(path, targetRate, maxCachedChunks = chunksPerStream)
            audioStreams[key] = created
            while (audioStreams.size > maxAudio) {
                val firstKey = audioStreams.keys.firstOrNull() ?: break
                val victim = audioStreams.remove(firstKey)
                if (victim != null) {
                    evicted = victim
                    break
                }
            }
            created
        }
        evicted?.let { runCatching { it.close() } }
        return source
    }

    fun getAudio(path: String, targetRate: Int): DecodedAudio? {
        val src = getAudioSource(path, targetRate) ?: return null
        return src.decodeBoundedForLegacy(maxSeconds = 120)
    }

    fun prewarmAudio(paths: List<String>, targetRate: Int) {
        val limit = if (memoryProfile.isLowRam) 2 else paths.size
        for (p in paths.take(limit)) {
            if (p.isNotEmpty()) {
                // Only decode the opening 4-second chunk so import finishes immediately regardless of track length.
                getAudioSource(p, targetRate)?.warmInitialChunk()
            }
        }
    }

    fun computePeaks(path: String, sampleRate: Int, fromTick: Long, toTick: Long, buckets: Int): List<Float> =
        computeAudioPeaksStreaming(path, sampleRate, fromTick, toTick, buckets) ?: List(buckets.coerceAtLeast(0)) { 0f }

    internal fun computePeaksOrNull(path: String, sampleRate: Int, fromTick: Long, toTick: Long, buckets: Int): List<Float>? =
        computeAudioPeaksStreaming(path, sampleRate, fromTick, toTick, buckets)

    fun invalidatePath(path: String) {
        val removedAudio = synchronized(audioStreams) {
            val keys = audioStreams.keys.filter { it.startsWith("$path@") }
            keys.mapNotNull { audioStreams.remove(it) }
        }
        removedAudio.forEach { runCatching { it.close() } }
        val removedVideo = synchronized(videoStreams) { videoStreams.remove(path) }
        runCatching { removedVideo?.close() }
    }
}

object MediaProber {
    val imageExt = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif", "dng", "tif", "tiff")
    val audioExt = setOf(
        "wav", "mp3", "m4a", "aac", "ogg", "oga", "flac", "opus", "wma",
        "amr", "awb", "mid", "midi", "aiff", "aif", "aifc", "alac", "ac3",
        "eac3", "dts", "mka", "caf", "mp2", "mp1", "3ga", "weba", "spx",
        "wv", "m4b", "m4p", "m4r", "pcm",
    )
    val videoExt = setOf(
        "mp4", "mov", "mkv", "webm", "3gp", "3g2", "m4v", "avi", "ts",
        "m2ts", "mts", "flv", "f4v", "wmv", "asf", "ogv", "mpg", "mpeg",
        "vob", "hevc", "h264", "divx", "rmvb", "mxf",
    )

    fun probe(path: String): ProbedMedia {
        val f = File(path)
        if (!f.isFile) throw MobileException("The file could not be read.")
        if (f.length() == 0L) throw MobileException("The file is empty.")
        val ext = f.extension.lowercase()
        val name = f.name

        if (ext in imageExt) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            var w = opts.outWidth
            var h = opts.outHeight
            if (w > 0 && h > 0) {
                val rot = runCatching { ExifInterface(path).rotationDegrees }.getOrDefault(0)
                if (rot == 90 || rot == 270) w = h.also { h = w }
                return ProbedMedia(MediaKind.IMAGE, name, path, 0L, w, h, hasAudio = false)
            }
        }

        if (ext == "wav" || WavParser.isWaveFile(f)) {
            WavParser.parseMetadata(f)?.let { meta ->
                val ticks = (meta.durationSec * TPS).toLong().coerceAtLeast(0L)
                return ProbedMedia(MediaKind.AUDIO, name, path, ticks, 0, 0, true)
            }
        }

        var fallbackHasVideo = false
        var fallbackHasAudio = false
        var fallbackDurTicks = 0L
        var fallbackW = 0
        var fallbackH = 0
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(path)
            val hasVideo = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val wRaw = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val hRaw = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val (w, h) = if (rot == 90 || rot == 270) hRaw to wRaw else wRaw to hRaw
            val durTicks = ((durMs.toDouble() / 1000.0) * TPS).toLong().coerceAtLeast(0L)

            fallbackHasVideo = hasVideo || (w > 0 && h > 0)
            fallbackHasAudio = hasAudio
            fallbackDurTicks = durTicks
            fallbackW = w
            fallbackH = h
        } catch (_: Exception) {
            // Try MediaExtractor and image decode fallback
        } finally {
            runCatching { r.release() }
        }

        if ((!fallbackHasVideo && !fallbackHasAudio) || fallbackDurTicks <= 0L) {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(path)
                for (i in 0 until ex.trackCount) {
                    val fmt = ex.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                    val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
                    val ticks = ((durUs.toDouble() / 1_000_000.0) * TPS).toLong().coerceAtLeast(0L)
                    if (ticks > fallbackDurTicks) fallbackDurTicks = ticks
                    if (mime.startsWith("video/")) {
                        fallbackHasVideo = true
                        if (fallbackW <= 0 && fmt.containsKey(MediaFormat.KEY_WIDTH)) fallbackW = fmt.getInteger(MediaFormat.KEY_WIDTH)
                        if (fallbackH <= 0 && fmt.containsKey(MediaFormat.KEY_HEIGHT)) fallbackH = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    } else if (mime.startsWith("audio/")) {
                        fallbackHasAudio = true
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { ex.release() }
            }
        }

        if (fallbackHasVideo || (fallbackW > 0 && fallbackH > 0)) {
            return ProbedMedia(MediaKind.VIDEO, name, path, fallbackDurTicks, fallbackW, fallbackH, fallbackHasAudio)
        }
        if (fallbackHasAudio || ext in audioExt) {
            return ProbedMedia(MediaKind.AUDIO, name, path, fallbackDurTicks, 0, 0, true)
        }

        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        if (opts.outWidth > 0 && opts.outHeight > 0) {
            return ProbedMedia(MediaKind.IMAGE, name, path, 0L, opts.outWidth, opts.outHeight, false)
        }
        throw MobileException("The file holds no media.")
    }
}

/**
 * Streams audio on demand in bounded 4-second stereo float chunks (~1.5 MB/chunk, max 8 cached chunks
 * per source) instead of loading entire long audio files into RAM. Supports WAV via O(1) RandomAccessFile
 * seeks and all Android-supported compressed audio/video containers via persistent MediaExtractor + MediaCodec.
 */
internal class StreamingAudioSource(
    private val path: String,
    val targetRate: Int,
    private val maxCachedChunks: Int = MAX_CACHED_CHUNKS,
) : AutoCloseable {
    val chunkFrames: Int = targetRate.coerceIn(8000, 192_000) * CHUNK_SECONDS

    private val lock = Any()
    private val chunkCache = object : LinkedHashMap<Long, FloatArray>(maxCachedChunks.coerceAtLeast(2) + 4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, FloatArray>?): Boolean =
            size > maxCachedChunks.coerceAtLeast(2)
    }

    private val file = File(path)
    private val wavMeta: WavParser.WavMetadata? =
        if (file.extension.equals("wav", ignoreCase = true) || WavParser.isWaveFile(file)) {
            WavParser.parseMetadata(file)?.takeIf { WavParser.isUncompressedPcm(it) }
        } else {
            null
        }

    private val wavTotalTargetFrames: Long = wavMeta?.let { m ->
        ((m.totalFrames.toDouble() / m.sampleRate.toDouble()) * targetRate).toLong().coerceAtLeast(0L)
    } ?: -1L

    // Persistent MediaExtractor / MediaCodec state for compressed & raw containers
    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var isRawPcm = false
    private var rawBuf: ByteBuffer? = null
    private var srcRate = targetRate
    private var srcChannels = 2
    private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
    private var inputDone = false
    private var outputDone = false
    private var decoderSawEos = false
    private var needsReopen = false
    private var eofTargetFrame: Long = Long.MAX_VALUE
    private var nextSeqChunkIdx: Long = -1L

    // Rolling resampler state: holds decoded source frames starting at `srcRingBaseFrame`
    private var srcRing = FloatArray(0)
    private var srcRingFrames = 0
    private var srcRingBaseFrame = 0L
    private var hasSeededPts = false
    private val codecInfo = MediaCodec.BufferInfo()

    fun warmInitialChunk() {
        runCatching { getChunk(0L) }
    }

    fun getChunk(chunkIdx: Long): FloatArray? {
        if (chunkIdx < 0L || !file.isFile) return null
        synchronized(lock) {
            chunkCache[chunkIdx]?.let { return it }
            if (wavMeta != null) {
                val built = readWavChunk(wavMeta, chunkIdx)
                if (built != null) chunkCache[chunkIdx] = built
                return built
            }
            if (chunkIdx * chunkFrames >= eofTargetFrame) return null
            var built = readMediaChunk(chunkIdx)
            if (built == null && needsReopen) {
                resetDecoderStateLocked()
                built = readMediaChunk(chunkIdx)
            }
            if (built != null) chunkCache[chunkIdx] = built
            return built
        }
    }

    fun decodeBoundedForLegacy(maxSeconds: Int): DecodedAudio? {
        val maxChunks = ((maxSeconds + CHUNK_SECONDS - 1) / CHUNK_SECONDS).coerceAtLeast(1)
        val chunks = ArrayList<FloatArray>()
        var totalFrames = 0
        for (idx in 0L until maxChunks.toLong()) {
            val c = getChunk(idx) ?: break
            if (c.isEmpty()) break
            chunks += c
            totalFrames += c.size / 2
            if (c.size / 2 < chunkFrames) break
        }
        if (totalFrames == 0) return null
        val out = FloatArray(totalFrames * 2)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return DecodedAudio(targetRate, 2, out)
    }

    private fun readWavChunk(meta: WavParser.WavMetadata, chunkIdx: Long): FloatArray? {
        val targetStart = chunkIdx * chunkFrames
        if (targetStart >= wavTotalTargetFrames) return null
        val outFrames = minOf(chunkFrames.toLong(), wavTotalTargetFrames - targetStart).toInt()
        if (outFrames <= 0) return null

        val ratio = meta.sampleRate.toDouble() / targetRate.toDouble()
        val srcStart = kotlin.math.floor(targetStart * ratio).toLong().coerceAtLeast(0L)
        val srcEnd = kotlin.math.ceil((targetStart + outFrames) * ratio).toLong() + 2L
        val srcCount = (srcEnd - srcStart).toInt().coerceAtLeast(1)
        val rawStereo = WavParser.readStereoFloatWindow(file, meta, srcStart, srcCount) ?: return null
        val rawFrames = rawStereo.size / 2
        if (rawFrames <= 0) return null

        val out = FloatArray(outFrames * 2)
        for (i in 0 until outFrames) {
            val pos = (targetStart + i) * ratio - srcStart.toDouble()
            val i0 = pos.toInt().coerceIn(0, rawFrames - 1)
            val i1 = (i0 + 1).coerceIn(0, rawFrames - 1)
            val f = (pos - i0).coerceIn(0.0, 1.0).toFloat()
            out[i * 2] = rawStereo[i0 * 2] * (1f - f) + rawStereo[i1 * 2] * f
            out[i * 2 + 1] = rawStereo[i0 * 2 + 1] * (1f - f) + rawStereo[i1 * 2 + 1] * f
        }
        return out
    }

    private fun resetDecoderStateLocked() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { extractor?.release() }
        extractor = null
        rawBuf = null
        inputDone = false
        outputDone = false
        decoderSawEos = false
        needsReopen = false
        hasSeededPts = false
        srcRingFrames = 0
        srcRingBaseFrame = 0L
        nextSeqChunkIdx = -1L
    }

    private fun ensureDecoderOpen(): Boolean {
        if (!needsReopen && extractor != null && (isRawPcm || codec != null)) return true
        if (needsReopen) resetDecoderStateLocked()
        if (!file.isFile || file.length() == 0L) return false
        val ex = MediaExtractor()
        try {
            ex.setDataSource(path)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = fmt
                    break
                }
            }
            if (trackIndex < 0 || format == null) {
                runCatching { ex.release() }
                return false
            }
            ex.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000) else targetRate
            srcChannels = (if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2).coerceIn(1, 8)
            pcmEncoding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            if (mime.equals(MediaFormat.MIMETYPE_AUDIO_RAW, ignoreCase = true)) {
                val cap = (if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 65_536).coerceIn(4096, 512 * 1024)
                rawBuf = ByteBuffer.allocate(cap)
                isRawPcm = true
                extractor = ex
                codec = null
            } else {
                val c = createAudioDecoder(mime, format)
                if (c == null) {
                    runCatching { ex.release() }
                    return false
                }
                isRawPcm = false
                extractor = ex
                codec = c
            }
            inputDone = false
            outputDone = false
            decoderSawEos = false
            needsReopen = false
            hasSeededPts = false
            srcRing = FloatArray(0)
            srcRingFrames = 0
            srcRingBaseFrame = 0L
            nextSeqChunkIdx = 0L
            return true
        } catch (_: Throwable) {
            runCatching { ex.release() }
            return false
        }
    }

    private fun seekToChunk(chunkIdx: Long) {
        val ex = extractor ?: return
        val targetUs = ((chunkIdx * chunkFrames).toDouble() / targetRate.toDouble() * 1_000_000.0).toLong()
        val seekUs = maxOf(0L, targetUs - 120_000L)
        try {
            ex.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            codec?.flush()
        } catch (_: Throwable) {
            needsReopen = true
            return
        }
        inputDone = false
        outputDone = false
        decoderSawEos = false
        hasSeededPts = false
        srcRingFrames = 0
        val ptsUs = ex.sampleTime
        srcRingBaseFrame = if (ptsUs >= 0L) {
            ((ptsUs.toDouble() / 1_000_000.0) * srcRate.coerceAtLeast(8000)).toLong()
        } else {
            ((seekUs.toDouble() / 1_000_000.0) * srcRate.coerceAtLeast(8000)).toLong()
        }
        nextSeqChunkIdx = chunkIdx
    }

    private fun readMediaChunk(wantedChunkIdx: Long): FloatArray? {
        if (!ensureDecoderOpen()) return null

        // Jump cleanly when seeking backwards or more than 2 chunks ahead of sequential cursor
        if (nextSeqChunkIdx < 0L || wantedChunkIdx < nextSeqChunkIdx || wantedChunkIdx > nextSeqChunkIdx + 2L) {
            seekToChunk(wantedChunkIdx)
            if (needsReopen) return null
        }

        // If 1 or 2 chunks ahead, step sequentially and cache intermediates
        while (nextSeqChunkIdx < wantedChunkIdx) {
            val intermediate = decodeSingleChunk(nextSeqChunkIdx) ?: return null
            chunkCache[nextSeqChunkIdx] = intermediate
            nextSeqChunkIdx++
        }
        val res = decodeSingleChunk(wantedChunkIdx)
        if (res != null && !needsReopen) nextSeqChunkIdx = wantedChunkIdx + 1L
        return res
    }

    private fun decodeSingleChunk(chunkIdx: Long): FloatArray? {
        val chunkStartFrame = chunkIdx * chunkFrames
        val out = FloatArray(chunkFrames * 2)
        var outFrames = 0
        var idleCount = 0
        var lastProgressMs = System.currentTimeMillis()

        for (i in 0 until chunkFrames) {
            val targetFrame = chunkStartFrame + i
            val ratio = srcRate.coerceAtLeast(8000).toDouble() / targetRate.toDouble()
            val desiredSrcPos = targetFrame.toDouble() * ratio
            val neededSrcIdx = (desiredSrcPos.toLong()) + 1L

            while (!outputDone && !needsReopen && srcRingBaseFrame + srcRingFrames <= neededSrcIdx) {
                val gotMore = pumpDecoderOnce()
                if (needsReopen) break
                val now = System.currentTimeMillis()
                if (!gotMore) {
                    idleCount++
                    // Some vendor codecs return INFO_TRY_AGAIN_LATER immediately without sleeping timeoutUs;
                    // yield briefly before counting a genuine stall so slow decoders never cut off mid-file.
                    if (idleCount >= 4) {
                        runCatching { Thread.sleep(2) }
                    }
                    if (idleCount > 300 && now - lastProgressMs > 2_500L) {
                        break
                    }
                } else {
                    idleCount = 0
                    lastProgressMs = now
                }
            }

            if (needsReopen) return null

            val availEnd = srcRingBaseFrame + srcRingFrames
            if (desiredSrcPos.toLong() >= availEnd) {
                // Only latch EOF permanently when the decoder genuinely reached end-of-stream.
                if (shouldLatchEof(decoderSawEos)) {
                    eofTargetFrame = minOf(eofTargetFrame, targetFrame)
                } else if (!outputDone) {
                    // Transient codec stall without EOS: trigger reopen recovery rather than poisoning EOF.
                    needsReopen = true
                    return null
                }
                break
            }

            if (srcRingFrames <= 0) break
            val localPos = desiredSrcPos - srcRingBaseFrame.toDouble()
            if (localPos < 0.0) {
                // Seek landed slightly past chunk start: emit silence until stream reaches synced frame
                out[i * 2] = 0f
                out[i * 2 + 1] = 0f
                outFrames = i + 1
                continue
            }
            val i0 = localPos.toInt().coerceIn(0, srcRingFrames - 1)
            val i1 = (i0 + 1).coerceIn(0, srcRingFrames - 1)
            val frac = (localPos - i0).coerceIn(0.0, 1.0).toFloat()
            out[i * 2] = srcRing[i0 * 2] * (1f - frac) + srcRing[i1 * 2] * frac
            out[i * 2 + 1] = srcRing[i0 * 2 + 1] * (1f - frac) + srcRing[i1 * 2 + 1] * frac
            outFrames = i + 1

            // Discard consumed source frames periodically to keep srcRing small (< 1 MB)
            if (i0 > 8192) {
                val keepFrom = i0 - 2
                val rem = srcRingFrames - keepFrom
                if (rem > 0) {
                    System.arraycopy(srcRing, keepFrom * 2, srcRing, 0, rem * 2)
                }
                srcRingBaseFrame += keepFrom
                srcRingFrames = maxOf(0, rem)
            }
        }

        if (outFrames <= 0) return null
        return if (outFrames == chunkFrames) out else out.copyOf(outFrames * 2)
    }

    private fun pumpDecoderOnce(): Boolean {
        val ex = extractor ?: return false
        if (isRawPcm) {
            val buf = rawBuf ?: return false
            buf.clear()
            val read = ex.readSampleData(buf, 0)
            if (read < 0) {
                decoderSawEos = true
                outputDone = true
                return false
            }
            if (!hasSeededPts && ex.sampleTime >= 0L) {
                srcRingBaseFrame = ((ex.sampleTime.toDouble() / 1_000_000.0) * srcRate.coerceAtLeast(8000)).toLong()
                hasSeededPts = true
            }
            ex.advance()
            if (read > 0) {
                buf.position(0)
                buf.limit(read)
                appendToRing(convertToStereoFloat(buf, read, srcChannels, pcmEncoding))
                return true
            }
            return true
        }

        val c = codec ?: return false
        return try {
            var progressed = false
            if (!inputDone) {
                val inIdx = c.dequeueInputBuffer(5_000)
                if (inIdx >= 0) {
                    val buf = c.getInputBuffer(inIdx)!!
                    val sampleSize = ex.readSampleData(buf, 0)
                    if (sampleSize < 0) {
                        c.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        c.queueInputBuffer(inIdx, 0, sampleSize, ex.sampleTime, 0)
                        ex.advance()
                    }
                    progressed = true
                }
            }

            val outIdx = c.dequeueOutputBuffer(codecInfo, 5_000)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFmt = c.outputFormat
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        val oldRate = srcRate
                        val newRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                        if (newRate != oldRate) {
                            srcRate = newRate
                            srcRingBaseFrame = RenderCaches.rescaleFrameIndex(srcRingBaseFrame, oldRate, newRate)
                        }
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                    }
                    progressed = true
                }
                outIdx >= 0 -> {
                    val outBuf = c.getOutputBuffer(outIdx)
                    if (!hasSeededPts && codecInfo.size > 0 && codecInfo.presentationTimeUs >= 0L) {
                        srcRingBaseFrame = ((codecInfo.presentationTimeUs.toDouble() / 1_000_000.0) * srcRate.coerceAtLeast(8000)).toLong()
                        hasSeededPts = true
                    }
                    if (outBuf != null && codecInfo.size > 0) {
                        outBuf.position(codecInfo.offset)
                        outBuf.limit(codecInfo.offset + codecInfo.size)
                        appendToRing(convertToStereoFloat(outBuf, codecInfo.size, srcChannels, pcmEncoding))
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    if ((codecInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        decoderSawEos = true
                        outputDone = true
                    }
                    progressed = true
                }
            }
            progressed
        } catch (_: Throwable) {
            needsReopen = true
            false
        }
    }

    private fun appendToRing(chunk: FloatArray) {
        if (chunk.isEmpty()) return
        val newFrames = chunk.size / 2
        val neededFloats = (srcRingFrames + newFrames) * 2
        if (srcRing.size < neededFloats) {
            srcRing = srcRing.copyOf(maxOf(neededFloats, maxOf(srcRing.size * 2, 32_768)))
        }
        System.arraycopy(chunk, 0, srcRing, srcRingFrames * 2, newFrames * 2)
        srcRingFrames += newFrames
    }

    override fun close() {
        synchronized(lock) {
            resetDecoderStateLocked()
            chunkCache.clear()
            srcRing = FloatArray(0)
        }
    }

    companion object {
        private const val CHUNK_SECONDS = 4
        private const val MAX_CACHED_CHUNKS = 6

        internal fun shouldLatchEof(decoderSawEos: Boolean): Boolean = decoderSawEos
    }
}

/**
 * Computes waveform peaks `[fromTick, toTick]` in bounded O(1) memory (< 256 KB) without caching
 * decoded PCM in RAM or contending with the live audio playback stream.
 */
private fun computeAudioPeaksStreaming(
    path: String,
    sampleRate: Int,
    fromTick: Long,
    toTick: Long,
    buckets: Int,
): List<Float>? {
    if (buckets <= 0 || toTick <= fromTick) return List(buckets.coerceAtLeast(0)) { 0f }
    val file = File(path)
    if (!file.isFile || file.length() == 0L) return null

    val fromSec = (fromTick.toDouble() / TPS).coerceAtLeast(0.0)
    val toSec = (toTick.toDouble() / TPS).coerceAtLeast(fromSec + 1e-4)
    val spanSec = toSec - fromSec
    val peaks = FloatArray(buckets)

    if (file.extension.equals("wav", ignoreCase = true) || WavParser.isWaveFile(file)) {
        WavParser.parseMetadata(file)?.takeIf { WavParser.isUncompressedPcm(it) }?.let { meta ->
            val totalFrames = meta.totalFrames
            val f0 = (fromSec * meta.sampleRate).toLong().coerceIn(0L, totalFrames)
            val f1 = (toSec * meta.sampleRate).toLong().coerceIn(f0, totalFrames)
            val blockFrames = 8192
            var cursor = f0
            while (cursor < f1) {
                val n = minOf(blockFrames.toLong(), f1 - cursor).toInt()
                val pcm = WavParser.readStereoFloatWindow(file, meta, cursor, n) ?: break
                val framesRead = pcm.size / 2
                if (framesRead == 0) break
                val step = maxOf(1, framesRead / 256)
                var i = 0
                while (i < framesRead) {
                    val sec = (cursor + i).toDouble() / meta.sampleRate.toDouble()
                    val b = (((sec - fromSec) / spanSec) * buckets).toInt().coerceIn(0, buckets - 1)
                    val l = kotlin.math.abs(pcm[i * 2])
                    val r = kotlin.math.abs(pcm[i * 2 + 1])
                    val p = maxOf(l, r)
                    if (p > peaks[b]) peaks[b] = p
                    i += step
                }
                cursor += framesRead
            }
            return peaks.map { it.coerceIn(0f, 1f) }
        }
    }

    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(path)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                trackIndex = i
                format = fmt
                break
            }
        }
        if (trackIndex < 0 || format == null) return List(buckets) { 0f }
        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return List(buckets) { 0f }
        var srcRate = (if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate).coerceAtLeast(8000)
        var srcChannels = (if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2).coerceIn(1, 8)
        var pcmEncoding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
        if (fromSec > 0.2) {
            extractor.seekTo((fromSec * 1_000_000.0).toLong(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }

        fun accumulateBlock(stereo: FloatArray, startSec: Double) {
            val frames = stereo.size / 2
            val step = maxOf(1, frames / 128)
            var i = 0
            while (i < frames) {
                val sec = startSec + i.toDouble() / srcRate.coerceAtLeast(8000).toDouble()
                if (sec in fromSec..toSec) {
                    val b = (((sec - fromSec) / spanSec) * buckets).toInt().coerceIn(0, buckets - 1)
                    val p = maxOf(kotlin.math.abs(stereo[i * 2]), kotlin.math.abs(stereo[i * 2 + 1]))
                    if (p > peaks[b]) peaks[b] = p
                }
                i += step
            }
        }

        if (mime.equals(MediaFormat.MIMETYPE_AUDIO_RAW, ignoreCase = true)) {
            val cap = (if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 65_536).coerceIn(4096, 512 * 1024)
            val buf = ByteBuffer.allocate(cap)
            var curFrame = (fromSec * srcRate).toLong()
            while (true) {
                buf.clear()
                val read = extractor.readSampleData(buf, 0)
                if (read < 0) break
                val ptsUs = extractor.sampleTime
                val sec = if (ptsUs >= 0L) ptsUs / 1_000_000.0 else curFrame.toDouble() / srcRate
                if (sec > toSec + 0.5) break
                if (read > 0) {
                    buf.position(0)
                    buf.limit(read)
                    val chunk = convertToStereoFloat(buf, read, srcChannels, pcmEncoding)
                    accumulateBlock(chunk, sec)
                    curFrame += chunk.size / 2
                }
                if (!extractor.advance()) break
            }
            return peaks.map { it.coerceIn(0f, 1f) }
        }

        codec = createAudioDecoder(mime, format) ?: return null
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var idleCount = 0
        var lastProgressMs = System.currentTimeMillis()
        var curFrame = (fromSec * srcRate).toLong()
        while (!outputDone) {
            var progressed = false
            if (!inputDone) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)!!
                    val sampleSize = extractor.readSampleData(buf, 0)
                    if (sampleSize < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                    progressed = true
                }
            }
            val outIdx = codec.dequeueOutputBuffer(info, 10_000)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFmt = codec.outputFormat
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        val oldRate = srcRate
                        val newRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                        if (newRate != oldRate) {
                            srcRate = newRate
                            curFrame = RenderCaches.rescaleFrameIndex(curFrame, oldRate, newRate)
                        }
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                    }
                    progressed = true
                }
                outIdx >= 0 -> {
                    progressed = true
                    val outBuf = codec.getOutputBuffer(outIdx)
                    val sec = if (info.presentationTimeUs >= 0L) info.presentationTimeUs / 1_000_000.0 else curFrame.toDouble() / srcRate
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val chunk = convertToStereoFloat(outBuf, info.size, srcChannels, pcmEncoding)
                        accumulateBlock(chunk, sec)
                        curFrame += chunk.size / 2
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || sec > toSec + 0.5) {
                        outputDone = true
                    }
                }
            }
            if (progressed) {
                idleCount = 0
                lastProgressMs = System.currentTimeMillis()
            } else {
                idleCount++
                if (idleCount >= 4) runCatching { Thread.sleep(2) }
                val stallMs = System.currentTimeMillis() - lastProgressMs
                val limit = if (inputDone) 250 else 600
                val maxStallMs = if (inputDone) 2_500L else 5_000L
                if (idleCount > limit && stallMs > maxStallMs) {
                    outputDone = true
                }
            }
        }
        return peaks.map { it.coerceIn(0f, 1f) }
    } catch (_: Throwable) {
        return null
    } finally {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { extractor.release() }
    }
}

private fun createAudioDecoder(mime: String, format: MediaFormat): MediaCodec? {
    fun tryCreate(): MediaCodec? {
        runCatching {
            val c = MediaCodec.createDecoderByType(mime)
            c.configure(format, null, null, 0)
            c.start()
            return c
        }
        val infos = runCatching { MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos }.getOrNull() ?: return null
        for (info in infos) {
            if (info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
            val configured = runCatching {
                val c = MediaCodec.createByCodecName(info.name)
                try {
                    c.configure(format, null, null, 0)
                    c.start()
                    c
                } catch (t: Throwable) {
                    runCatching { c.release() }
                    throw t
                }
            }.getOrNull()
            if (configured != null) return configured
        }
        return null
    }

    return tryCreate() ?: run {
        // Free idle video/audio decoders on codec-constrained 2 GB RAM devices and retry once.
        RenderCaches.evictCodecsForAudioSlot()
        tryCreate()
    }
}

private fun convertToStereoFloat(buf: ByteBuffer, size: Int, channels: Int, encoding: Int): FloatArray {
    val le = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
    val bytesPerSample = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_FLOAT -> 4
        21 -> 3 // ENCODING_PCM_24BIT_PACKED (API 31+)
        22 -> 4 // ENCODING_PCM_32BIT (API 31+)
        else -> 2 // ENCODING_PCM_16BIT
    }
    val frames = size / (bytesPerSample * channels).coerceAtLeast(1)
    val out = FloatArray(frames * 2)

    fun readNextSample(): Float = when (encoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> le.getFloat()
        AudioFormat.ENCODING_PCM_8BIT -> ((le.get().toInt() and 0xFF) - 128) / 128f
        21 -> { // 24-bit little-endian signed packed
            val b0 = le.get().toInt() and 0xFF
            val b1 = le.get().toInt() and 0xFF
            val b2 = le.get().toInt()
            ((b2 shl 16) or (b1 shl 8) or b0) / 8_388_608f
        }
        22 -> le.getInt() / 2_147_483_648f
        else -> le.getShort() / 32768f
    }

    for (i in 0 until frames) {
        val l = readNextSample()
        val r = if (channels >= 2) {
            val v = readNextSample()
            for (c in 2 until channels) {
                readNextSample()
            }
            v
        } else {
            l
        }
        out[i * 2] = l
        out[i * 2 + 1] = r
    }
    return out
}
