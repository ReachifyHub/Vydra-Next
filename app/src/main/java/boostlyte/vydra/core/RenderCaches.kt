package boostlyte.vydra.core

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
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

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
internal class RetrieverPool(private val maxSize: Int = 5) {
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
                if (map.size > maxSize) {
                    val firstKey = map.keys.first()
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

object RenderCaches {
    private val stills = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val videoFrames = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val retrievers = RetrieverPool(maxSize = 5)
    private val decodedAudio = ConcurrentHashMap<String, DecodedAudio>()

    fun trimAll() {
        stills.evictAll()
        videoFrames.evictAll()
        retrievers.releaseAll()
        if (decodedAudio.size > 16) decodedAudio.clear()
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

    fun getVideoFrame(path: String, mediaTimeTicks: Long, maxLong: Int, draft: Boolean): Bitmap? {
        if (!File(path).isFile) return null
        val stepUs = if (draft) 66_666L else 33_333L
        val us = (mediaTimeTicks.toDouble() / TPS * 1_000_000.0).toLong().coerceAtLeast(0L)
        val quantizedUs = (us / stepUs) * stepUs
        val bucketSide = maxLong.coerceIn(64, 2160)
        val key = "$path@$quantizedUs@$bucketSide"
        videoFrames.get(key)?.let { if (!it.isRecycled) return it }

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

    fun getAudio(path: String, targetRate: Int): DecodedAudio? {
        val key = "$path@$targetRate"
        decodedAudio[key]?.let { return it }
        val decoded = decodeAudioFile(path, targetRate) ?: return null
        decodedAudio[key] = decoded
        return decoded
    }

    fun prewarmAudio(paths: List<String>, targetRate: Int) {
        for (p in paths) {
            if (p.isNotEmpty()) getAudio(p, targetRate)
        }
    }

    fun invalidatePath(path: String) {
        decodedAudio.keys.filter { it.startsWith("$path@") }.forEach { decodedAudio.remove(it) }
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

        if (ext == "wav") {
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

private fun decodeAudioFile(path: String, targetRate: Int): DecodedAudio? {
    val file = File(path)
    if (!file.isFile) return null
    if (file.extension.equals("wav", ignoreCase = true)) {
        decodeWavFile(file, targetRate)?.let { return it }
    }
    val extractor = MediaExtractor()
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
        if (trackIndex < 0 || format == null) return null
        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else targetRate
        var srcChannels = (if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2).coerceIn(1, 8)
        var pcmEncoding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }

        // Raw PCM container (e.g. uncompressed WAV/AIFF exposed as audio/raw): copy samples directly without MediaCodec
        if (mime.equals(MediaFormat.MIMETYPE_AUDIO_RAW, ignoreCase = true)) {
            val cap = (if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 65_536).coerceIn(4096, 512 * 1024)
            val buf = ByteBuffer.allocate(cap)
            val outChunks = ArrayList<FloatArray>()
            var totalFloats = 0
            while (totalFloats <= targetRate * 2 * 600) {
                buf.clear()
                val read = extractor.readSampleData(buf, 0)
                if (read < 0) break
                if (read > 0) {
                    buf.position(0)
                    buf.limit(read)
                    val chunk = convertToStereoFloat(buf, read, srcChannels, pcmEncoding)
                    outChunks.add(chunk)
                    totalFloats += chunk.size
                }
                if (!extractor.advance()) break
            }
            if (totalFloats == 0) return null
            val combined = FloatArray(totalFloats)
            var pos = 0
            for (c in outChunks) {
                System.arraycopy(c, 0, combined, pos, c.size)
                pos += c.size
            }
            val resampled = if (srcRate == targetRate || srcRate <= 0) combined else resampleStereo(combined, srcRate, targetRate)
            return DecodedAudio(targetRate, 2, resampled)
        }

        val codec = createAudioDecoder(mime, format) ?: return null

        val outChunks = ArrayList<FloatArray>()
        var totalFloats = 0
        var inputDone = false
        var outputDone = false
        var idleAfterEos = 0
        var totalIdle = 0
        val info = MediaCodec.BufferInfo()

        try {
            while (!outputDone) {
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
                            srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                        idleAfterEos = 0
                        totalIdle = 0
                    }
                    outIdx >= 0 -> {
                        idleAfterEos = 0
                        totalIdle = 0
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = convertToStereoFloat(outBuf, info.size, srcChannels, pcmEncoding)
                            outChunks.add(chunk)
                            totalFloats += chunk.size
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                        if (totalFloats > targetRate * 2 * 600) outputDone = true // safety cap ~10 min
                    }
                    else -> {
                        totalIdle++
                        if (inputDone) {
                            idleAfterEos++
                            if (idleAfterEos > 150) outputDone = true
                        } else if (totalIdle > 500) {
                            outputDone = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }

        val combined = FloatArray(totalFloats)
        var pos = 0
        for (c in outChunks) {
            System.arraycopy(c, 0, combined, pos, c.size)
            pos += c.size
        }
        val resampled = if (srcRate == targetRate || srcRate <= 0) combined else resampleStereo(combined, srcRate, targetRate)
        return DecodedAudio(targetRate, 2, resampled)
    } catch (_: Throwable) {
        return null
    } finally {
        runCatching { extractor.release() }
    }
}

private fun createAudioDecoder(mime: String, format: MediaFormat): MediaCodec? {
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

private fun decodeWavFile(file: File, targetRate: Int): DecodedAudio? {
    val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
    val (srcRate, stereo) = WavParser.decodeToStereoFloat(bytes) ?: return null
    val resampled = if (srcRate == targetRate || srcRate <= 0) stereo else resampleStereo(stereo, srcRate, targetRate)
    return DecodedAudio(targetRate, 2, resampled)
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

private fun resampleStereo(src: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
    val srcFrames = src.size / 2
    if (srcFrames == 0) return FloatArray(0)
    val dstFrames = ((srcFrames.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
    val out = FloatArray(dstFrames * 2)
    val ratio = srcRate.toDouble() / dstRate.toDouble()
    for (i in 0 until dstFrames) {
        val pos = i * ratio
        val i0 = pos.toInt().coerceIn(0, srcFrames - 1)
        val i1 = (i0 + 1).coerceIn(0, srcFrames - 1)
        val f = (pos - i0).toFloat()
        out[i * 2] = src[i0 * 2] * (1f - f) + src[i1 * 2] * f
        out[i * 2 + 1] = src[i0 * 2 + 1] * (1f - f) + src[i1 * 2 + 1] * f
    }
    return out
}
