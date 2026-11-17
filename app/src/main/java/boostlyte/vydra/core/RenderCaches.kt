package boostlyte.vydra.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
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

object RenderCaches {
    private val stills = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val videoFrames = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val retrievers = LinkedHashMap<String, MediaMetadataRetriever>()
    private val decodedAudio = ConcurrentHashMap<String, DecodedAudio>()

    fun trimAll() {
        stills.evictAll()
        videoFrames.evictAll()
        synchronized(retrievers) {
            retrievers.values.forEach { runCatching { it.release() } }
            retrievers.clear()
        }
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
        val stepUs = if (draft) 100_000L else 33_333L
        val us = (mediaTimeTicks.toDouble() / TPS * 1_000_000.0).toLong().coerceAtLeast(0L)
        val quantizedUs = (us / stepUs) * stepUs
        val bucketSide = maxLong.coerceIn(64, 2160)
        val key = "$path@$quantizedUs@$bucketSide"
        videoFrames.get(key)?.let { if (!it.isRecycled) return it }

        val r = synchronized(retrievers) {
            retrievers[path] ?: MediaMetadataRetriever().also {
                it.setDataSource(path)
                retrievers[path] = it
                if (retrievers.size > 6) {
                    val firstKey = retrievers.keys.first()
                    runCatching { retrievers.remove(firstKey)?.release() }
                }
            }
        }
        val opt = if (draft) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST
        val bmp = synchronized(r) {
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
    private val imageExt = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif")
    private val audioExt = setOf("wav", "mp3", "m4a", "aac", "ogg", "flac", "opus")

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
            readWavInfo(f)?.let { return it }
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

    private fun readWavInfo(f: File): ProbedMedia? {
        if (f.length() < 44) return null
        val hdr = ByteArray(44)
        f.inputStream().use { if (it.read(hdr) < 44) return null }
        val buf = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        if (hdr[0].toInt() != 'R'.code || hdr[1].toInt() != 'I'.code || hdr[8].toInt() != 'W'.code) return null
        val byteRate = buf.getInt(28).coerceAtLeast(1)
        val dataBytes = (f.length() - 44).coerceAtLeast(0L)
        val secs = dataBytes.toDouble() / byteRate.toDouble()
        val ticks = (secs * TPS).toLong().coerceAtLeast(0L)
        return ProbedMedia(MediaKind.AUDIO, f.name, f.absolutePath, ticks, 0, 0, true)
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
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val outChunks = ArrayList<FloatArray>()
        var totalFloats = 0
        var inputDone = false
        var outputDone = false
        var idleAfterEos = 0
        var totalIdle = 0
        val info = MediaCodec.BufferInfo()
        var pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT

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
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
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
    } catch (_: Exception) {
        return null
    } finally {
        runCatching { extractor.release() }
    }
}

private fun decodeWavFile(file: File, targetRate: Int): DecodedAudio? {
    val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
    if (bytes.size < 44) return null
    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val channels = bb.getShort(22).toInt().coerceIn(1, 2)
    val srcRate = bb.getInt(24).coerceIn(8000, 192_000)
    val bitsPerSample = bb.getShort(34).toInt()
    val dataOffset = 44
    val sampleCount = (bytes.size - dataOffset) / ((bitsPerSample / 8) * channels).coerceAtLeast(1)
    if (sampleCount <= 0) return null

    val stereo = FloatArray(sampleCount * 2)
    var idx = dataOffset
    for (i in 0 until sampleCount) {
        val l: Float
        val r: Float
        if (bitsPerSample == 16) {
            l = bb.getShort(idx) / 32768f
            idx += 2
            r = if (channels == 2) {
                val v = bb.getShort(idx) / 32768f
                idx += 2
                v
            } else l
        } else if (bitsPerSample == 32) {
            l = bb.getFloat(idx)
            idx += 4
            r = if (channels == 2) {
                val v = bb.getFloat(idx)
                idx += 4
                v
            } else l
        } else {
            return null
        }
        stereo[i * 2] = l
        stereo[i * 2 + 1] = r
    }
    val resampled = if (srcRate == targetRate) stereo else resampleStereo(stereo, srcRate, targetRate)
    return DecodedAudio(targetRate, 2, resampled)
}

private fun convertToStereoFloat(buf: ByteBuffer, size: Int, channels: Int, encoding: Int): FloatArray {
    val le = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
    val isFloat = encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT
    val bytesPerSample = if (isFloat) 4 else 2
    val frames = size / (bytesPerSample * channels).coerceAtLeast(1)
    val out = FloatArray(frames * 2)
    for (i in 0 until frames) {
        val l = if (isFloat) le.getFloat() else le.getShort() / 32768f
        val r = if (channels >= 2) {
            val v = if (isFloat) le.getFloat() else le.getShort() / 32768f
            for (c in 2 until channels) {
                if (isFloat) le.getFloat() else le.getShort()
            }
            v
        } else l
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
