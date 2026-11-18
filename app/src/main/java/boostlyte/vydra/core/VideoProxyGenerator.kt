package boostlyte.vydra.core

import android.app.ActivityManager
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ProxyProfile(
    val targetShortSide: Int,
    val fps: Int,
    val bitrateBps: Int,
    val syncEveryFrames: Int,
)

object VideoProxyGenerator {
    private const val MIN_SOURCE_SHORT_FOR_PROXY = 360

    fun profileForDevice(context: Context): ProxyProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val isLowRam = (am?.isLowRamDevice == true) || (mi.totalMem in 1L..3_800_000_000L)
        return if (isLowRam) {
            ProxyProfile(
                targetShortSide = 360,
                fps = 24,
                bitrateBps = 950_000,
                syncEveryFrames = 6,
            )
        } else {
            ProxyProfile(
                targetShortSide = 540,
                fps = 30,
                bitrateBps = 1_650_000,
                syncEveryFrames = 7,
            )
        }
    }

    fun shouldCreateProxy(srcPath: String, profile: ProxyProfile): Boolean {
        val file = File(srcPath)
        if (!file.isFile || file.length() < 64 * 1024L) return false
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(srcPath)
            val hasVideo = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            if (!hasVideo) return false
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val shortSide = min(w, h)
            if (shortSide <= 0 || durMs < 400L) return false
            if (shortSide > profile.targetShortSide) return true
            val approxBitrate = ((file.length() * 8_000.0) / durMs).roundToInt()
            shortSide >= MIN_SOURCE_SHORT_FOR_PROXY && approxBitrate > profile.bitrateBps * 2
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { r.release() }
        }
    }

    /**
     * Transcodes a fast video-only H.264 editing proxy with frequent keyframes and zero B-frames
     * using GPU Surface-to-Surface decoding and encoding. Reports normalized 0f..1f progress
     * via [onProgress] and returns true on success.
     */
    fun generateProxy(
        srcPath: String,
        outFile: File,
        profile: ProxyProfile,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean,
    ): Boolean {
        val srcFile = File(srcPath)
        if (!srcFile.isFile) return false
        outFile.parentFile?.mkdirs()
        val tmpFile = File(outFile.parentFile, "${outFile.nameWithoutExtension}.tmp.mp4")
        tmpFile.delete()

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var encInputSurface: Surface? = null
        var eglSurface: EglOesSurface? = null
        var surfaceTexture: SurfaceTexture? = null
        var decOutputSurface: Surface? = null
        var stThread: HandlerThread? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var muxerStopAttempted = false
        var wroteVideoSamples = 0

        try {
            extractor.setDataSource(srcPath)
            var trackIndex = -1
            var inFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    trackIndex = i
                    inFormat = fmt
                    break
                }
            }
            if (trackIndex < 0 || inFormat == null) return false
            extractor.selectTrack(trackIndex)

            val mime = inFormat.getString(MediaFormat.KEY_MIME) ?: return false
            val rawW = if (inFormat.containsKey(MediaFormat.KEY_WIDTH)) inFormat.getInteger(MediaFormat.KEY_WIDTH) else 0
            val rawH = if (inFormat.containsKey(MediaFormat.KEY_HEIGHT)) inFormat.getInteger(MediaFormat.KEY_HEIGHT) else 0
            if (rawW <= 0 || rawH <= 0) return false

            var durationUs = if (inFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            var rotation = if (inFormat.containsKey(MediaFormat.KEY_ROTATION)) inFormat.getInteger(MediaFormat.KEY_ROTATION) else 0
            if (rotation == 0 || durationUs <= 0L) {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(srcPath)
                    if (rotation == 0) {
                        rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    }
                    if (durationUs <= 0L) {
                        durationUs = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1_000L
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { r.release() }
                }
            }
            if (inFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                inFormat.setInteger(MediaFormat.KEY_ROTATION, 0)
            }

            val srcFps = if (inFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                runCatching { inFormat.getInteger(MediaFormat.KEY_FRAME_RATE) }
                    .getOrElse {
                        runCatching { inFormat.getFloat(MediaFormat.KEY_FRAME_RATE).roundToInt() }.getOrDefault(30)
                    }
                    .coerceIn(12, 120)
            } else {
                30
            }
            val targetFps = min(srcFps, profile.fps).coerceIn(15, 30)
            val minFrameIntervalUs = (1_000_000L / targetFps) - 1_000L

            val rawShort = min(rawW, rawH).coerceAtLeast(2)
            val targetShort = min(rawShort, profile.targetShortSide).coerceAtLeast(64)
            val scale = targetShort.toDouble() / rawShort.toDouble()

            val configured = configureAvcEncoder(
                desiredW = (rawW * scale).roundToInt(),
                desiredH = (rawH * scale).roundToInt(),
                targetFps = targetFps,
                bitrateBps = profile.bitrateBps,
            ) ?: return false

            encoder = configured.codec
            val outW = configured.width
            val outH = configured.height

            encInputSurface = encoder.createInputSurface()
            eglSurface = EglOesSurface(encInputSurface, outW, outH)
            encoder.start()

            stThread = HandlerThread("vydra-proxy-st").apply { start() }
            val stHandler = Handler(stThread.looper)
            val frameSync = FrameSync()
            surfaceTexture = SurfaceTexture(eglSurface.oesTextureId).apply {
                setDefaultBufferSize(rawW, rawH)
                setOnFrameAvailableListener({ frameSync.markAvailable() }, stHandler)
            }
            decOutputSurface = Surface(surfaceTexture)

            decoder = createConfiguredVideoDecoder(mime, inFormat, decOutputSurface) ?: return false

            muxer = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) {
                muxer.setOrientationHint(((rotation % 360) + 360) % 360)
            }

            var videoTrack = -1
            var pendingOutputFormat: MediaFormat? = null
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var lastEncodedPtsUs = -1L
            var lastMuxedPtsUs = -1L
            var encodedFrames = 0
            var lastReportedPct = -1
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val stMatrix = FloatArray(16)

            fun drainEncoder(timeoutUs: Long) {
                val enc = encoder ?: return
                val mx = muxer ?: return
                while (!encoderDone) {
                    val outIdx = enc.dequeueOutputBuffer(encInfo, timeoutUs)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (videoTrack < 0 && pendingOutputFormat == null) {
                                pendingOutputFormat = enc.outputFormat
                            }
                        }
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx >= 0 -> {
                            val buf = enc.getOutputBuffer(outIdx)
                            if (buf != null && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encInfo.size > 0) {
                                if (!muxerStarted) {
                                    val fmt = pendingOutputFormat ?: enc.outputFormat
                                    if (videoTrack < 0) {
                                        videoTrack = mx.addTrack(fmt)
                                    }
                                    mx.start()
                                    muxerStarted = true
                                }
                                buf.position(encInfo.offset)
                                buf.limit(encInfo.offset + encInfo.size)
                                val fixedPts = max(encInfo.presentationTimeUs, lastMuxedPtsUs + 1L)
                                lastMuxedPtsUs = fixedPts
                                val writeInfo = MediaCodec.BufferInfo().apply {
                                    set(encInfo.offset, encInfo.size, fixedPts, encInfo.flags)
                                }
                                mx.writeSampleData(videoTrack, buf, writeInfo)
                                wroteVideoSamples++
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                encoderDone = true
                                break
                            }
                        }
                        else -> break
                    }
                }
            }

            onProgress(0f)
            while (!encoderDone && !isCancelled()) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                if (!decoderDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 5_000L)
                    if (outIdx >= 0) {
                        val eos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val ptsUs = decInfo.presentationTimeUs
                        val shouldRender = decInfo.size > 0 &&
                            (lastEncodedPtsUs < 0L || ptsUs - lastEncodedPtsUs >= minFrameIntervalUs)

                        if (shouldRender) frameSync.reset()
                        decoder.releaseOutputBuffer(outIdx, shouldRender)

                        if (shouldRender && !isCancelled()) {
                            if (frameSync.awaitNewImage(1_500L)) {
                                eglSurface.makeCurrent()
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(stMatrix)
                                if (encodedFrames > 0 && encodedFrames % profile.syncEveryFrames == 0) {
                                    runCatching {
                                        encoder.setParameters(Bundle().apply {
                                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                                        })
                                    }
                                }
                                eglSurface.drawFrame(stMatrix, ptsUs * 1_000L)
                                lastEncodedPtsUs = ptsUs
                                encodedFrames++
                                if (durationUs > 0L) {
                                    val frac = (ptsUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 0.99f)
                                    val pct = (frac * 100f).toInt()
                                    if (pct != lastReportedPct) {
                                        lastReportedPct = pct
                                        onProgress(frac)
                                    }
                                }
                            }
                        }

                        if (eos) {
                            decoderDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }

                drainEncoder(if (decoderDone) 10_000L else 0L)
            }

            if (isCancelled() || !muxerStarted || wroteVideoSamples == 0) {
                return false
            }
            muxerStopAttempted = true
            muxer.stop()
            muxerStarted = false
            val ok = tmpFile.isFile && tmpFile.length() > 1024L && tmpFile.renameTo(outFile)
            if (ok) onProgress(1f)
            return ok
        } catch (_: Throwable) {
            return false
        } finally {
            // Stop and release codecs BEFORE freeing their attached Surfaces/SurfaceTexture to avoid native BufferQueue aborts.
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { decOutputSurface?.release() }
            runCatching { surfaceTexture?.release() }
            runCatching { stThread?.quitSafely() }

            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { eglSurface?.release() }
            runCatching { encInputSurface?.release() }

            if (muxerStarted && !muxerStopAttempted && wroteVideoSamples > 0) {
                muxerStopAttempted = true
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
            if (tmpFile.exists()) runCatching { tmpFile.delete() }
        }
    }

    private data class ConfiguredEncoder(val codec: MediaCodec, val width: Int, val height: Int)

    private fun configureAvcEncoder(
        desiredW: Int,
        desiredH: Int,
        targetFps: Int,
        bitrateBps: Int,
    ): ConfiguredEncoder? {
        val candidateCodecs = findAvcEncoderInfos()
        val tryPrimary = listOfNotNull(
            runCatching { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC) }.getOrNull(),
        )

        // Try capabilities-aligned configuration first across candidate encoders
        for (info in candidateCodecs) {
            val vCaps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities }.getOrNull()
            val (w, h, br, fps) = fitEncoderParams(vCaps, desiredW, desiredH, targetFps, bitrateBps)
            val attempt = tryOpenAvcEncoder(info.name, w, h, fps, br)
            if (attempt != null) return ConfiguredEncoder(attempt, w, h)
        }

        // Generic fallback on platform default AVC encoder at conservative 360p aligned size
        for (codec in tryPrimary) {
            val w = align16(desiredW)
            val h = align16(desiredH)
            if (tryConfigureEncoderVariants(codec, w, h, targetFps, bitrateBps)) {
                return ConfiguredEncoder(codec, w, h)
            }
            runCatching { codec.release() }
        }
        return null
    }

    private fun findAvcEncoderInfos(): List<MediaCodecInfo> {
        val all = runCatching { MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos }.getOrNull() ?: return emptyList()
        val matching = all.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
        }
        // Prefer hardware-accelerated encoders before software codecs
        return matching.sortedBy { info ->
            val n = info.name.lowercase()
            when {
                n.startsWith("omx.google.") || n.startsWith("c2.android.") -> 1
                else -> 0
            }
        }
    }

    private data class FittedParams(val w: Int, val h: Int, val bitrate: Int, val fps: Int)

    private fun fitEncoderParams(
        caps: MediaCodecInfo.VideoCapabilities?,
        desiredW: Int,
        desiredH: Int,
        desiredFps: Int,
        desiredBitrate: Int,
    ): FittedParams {
        if (caps == null) {
            return FittedParams(align16(desiredW), align16(desiredH), desiredBitrate, desiredFps)
        }
        val wAlign = caps.widthAlignment.coerceAtLeast(2)
        val hAlign = caps.heightAlignment.coerceAtLeast(2)
        val supportedW = caps.supportedWidths
        val supportedH = caps.supportedHeights
        var w = alignTo(((desiredW + wAlign / 2) / wAlign) * wAlign, wAlign)
            .coerceIn(supportedW.lower, supportedW.upper)
        var h = alignTo(((desiredH + hAlign / 2) / hAlign) * hAlign, hAlign)
            .coerceIn(supportedH.lower, supportedH.upper)
        w = alignDownToRange(w, wAlign, supportedW.lower, supportedW.upper)
        h = alignDownToRange(h, hAlign, supportedH.lower, supportedH.upper)

        var fps = desiredFps
        if (!caps.isSizeSupported(w, h) || !caps.areSizeAndRateSupported(w, h, fps.toDouble())) {
            val scaleDown = 0.75
            val w2 = alignDownToRange((w * scaleDown).roundToInt(), wAlign, supportedW.lower, supportedW.upper)
            val h2 = alignDownToRange((h * scaleDown).roundToInt(), hAlign, supportedH.lower, supportedH.upper)
            if (caps.isSizeSupported(w2, h2)) {
                w = w2
                h = h2
            }
            if (!caps.areSizeAndRateSupported(w, h, fps.toDouble())) {
                fps = min(fps, 24)
            }
        }
        val brRange = caps.bitrateRange
        val br = desiredBitrate.coerceIn(brRange.lower, brRange.upper)
        return FittedParams(w, h, br, fps)
    }

    private fun alignTo(v: Int, align: Int): Int = ((v + align - 1) / align) * align

    private fun alignDownToRange(v: Int, align: Int, minVal: Int, maxVal: Int): Int {
        val clamped = v.coerceIn(minVal, maxVal)
        val aligned = (clamped / align) * align
        return if (aligned >= minVal) aligned else ((minVal + align - 1) / align) * align
    }

    private fun tryOpenAvcEncoder(name: String, w: Int, h: Int, fps: Int, bitrateBps: Int): MediaCodec? {
        val codec = runCatching { MediaCodec.createByCodecName(name) }.getOrNull() ?: return null
        if (tryConfigureEncoderVariants(codec, w, h, fps, bitrateBps)) return codec
        runCatching { codec.release() }
        return null
    }

    private fun tryConfigureEncoderVariants(
        codec: MediaCodec,
        w: Int,
        h: Int,
        fps: Int,
        bitrateBps: Int,
    ): Boolean {
        val variants = listOf(true, false)
        for (withMaxBFrames in variants) {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (withMaxBFrames && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            val ok = runCatching {
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                true
            }.getOrDefault(false)
            if (ok) return true
            runCatching { codec.reset() }
        }
        return false
    }

    private fun createConfiguredVideoDecoder(
        mime: String,
        format: MediaFormat,
        outputSurface: Surface,
    ): MediaCodec? {
        val primary = runCatching {
            val c = MediaCodec.createDecoderByType(mime)
            try {
                c.configure(format, outputSurface, null, 0)
                c.start()
                c
            } catch (t: Throwable) {
                runCatching { c.release() }
                throw t
            }
        }.getOrNull()
        if (primary != null) return primary

        val infos = runCatching { MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos }.getOrNull() ?: return null
        for (info in infos) {
            if (info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
            val fallback = runCatching {
                val c = MediaCodec.createByCodecName(info.name)
                try {
                    c.configure(format, outputSurface, null, 0)
                    c.start()
                    c
                } catch (t: Throwable) {
                    runCatching { c.release() }
                    throw t
                }
            }.getOrNull()
            if (fallback != null) return fallback
        }
        return null
    }

    private fun align16(v: Int): Int = (((v + 8) / 16) * 16).coerceAtLeast(64)

    private class FrameSync {
        private val lock = Object()
        private var available = false

        fun reset() = synchronized(lock) { available = false }

        fun markAvailable() = synchronized(lock) {
            available = true
            lock.notifyAll()
        }

        fun awaitNewImage(timeoutMs: Long): Boolean = synchronized(lock) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!available) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0L) return false
                try {
                    lock.wait(rem)
                } catch (_: InterruptedException) {
                    return false
                }
            }
            available = false
            true
        }
    }
}

private class EglOesSurface(
    surface: Surface,
    private val width: Int,
    private val height: Int,
) {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val programId: Int
    val oesTextureId: Int
    private val posHandle: Int
    private val texHandle: Int
    private val matrixHandle: Int
    private val samplerHandle: Int

    private val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                    1f, -1f, 1f, 0f,
                    -1f, 1f, 0f, 1f,
                    1f, 1f, 1f, 1f,
                )
            )
            position(0)
        }

    init {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw MobileException("Unable to get EGL14 display.")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw MobileException("Unable to initialize EGL14.")
        }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw MobileException("Unable to find RGB888+recordable EGL config.")
        }

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw MobileException("Unable to create EGL context.")

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surface, surfaceAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw MobileException("Unable to create EGL window surface.")

        makeCurrent()

        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        programId = GLES20.glCreateProgram().also { p ->
            GLES20.glAttachShader(p, vs)
            GLES20.glAttachShader(p, fs)
            GLES20.glLinkProgram(p)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
        }
        posHandle = GLES20.glGetAttribLocation(programId, "aPos")
        texHandle = GLES20.glGetAttribLocation(programId, "aTex")
        matrixHandle = GLES20.glGetUniformLocation(programId, "uTexMatrix")
        samplerHandle = GLES20.glGetUniformLocation(programId, "uTex")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    fun makeCurrent() {
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw MobileException("eglMakeCurrent failed.")
        }
    }

    fun drawFrame(texMatrix: FloatArray, presentationTimeNs: Long) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(samplerHandle, 0)
        GLES20.glUniformMatrix4fv(matrixHandle, 1, false, texMatrix, 0)

        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(posHandle)
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)

        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(texHandle)
        GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                makeCurrent()
                GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                GLES20.glDeleteProgram(programId)
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val VERTEX_SHADER =
            "attribute vec2 aPos;\n" +
                "attribute vec2 aTex;\n" +
                "uniform mat4 uTexMatrix;\n" +
                "varying vec2 vTex;\n" +
                "void main() {\n" +
                "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
                "  vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;\n" +
                "}\n"
        private const val FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "varying vec2 vTex;\n" +
                "uniform samplerExternalOES uTex;\n" +
                "void main() {\n" +
                "  gl_FragColor = texture2D(uTex, vTex);\n" +
                "}\n"
    }
}
