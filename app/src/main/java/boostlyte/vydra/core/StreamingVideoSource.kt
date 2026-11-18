package boostlyte.vydra.core

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Persistent sequential video frame decoder backed by [MediaExtractor] + hardware [MediaCodec]
 * decoding onto an offscreen [SurfaceTexture] and GPU-downscaled via an EGL FBO.
 *
 * Avoids [MediaMetadataRetriever] per-frame IPC and keyframe re-seeking during continuous
 * playback, scrubbing, and export while preserving container orientation and crop matrices.
 */
internal class StreamingVideoSource(
    private val path: String,
) : AutoCloseable {
    private data class DecodedVideoFrame(
        val ptsUs: Long,
        val bitmap: Bitmap,
    )

    private val lock = Any()
    private val file = File(path)

    private var extractor: MediaExtractor? = null
    private var decoder: MediaCodec? = null
    private var decOutputSurface: Surface? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var stThread: HandlerThread? = null
    private var eglRenderer: EglOffscreenRenderer? = null
    private var frameSync: FrameSync? = null

    private var rawW = 0
    private var rawH = 0
    private var displayW = 0
    private var displayH = 0
    private var rotation = 0

    private var inputDone = false
    private var outputDone = false
    private var eofReached = false
    private var hasDecodedAny = false
    private var codecFailed = false
    private var latestSurfacePtsUs = -1L

    private var currFrame: DecodedVideoFrame? = null
    private var aheadFrame: DecodedVideoFrame? = null

    private val bufInfo = MediaCodec.BufferInfo()
    private val stMatrix = FloatArray(16)
    private var pixelBuf: ByteBuffer? = null

    fun frameAt(targetUs: Long, maxLong: Int): Bitmap? {
        if (targetUs < 0L || !file.isFile) return null
        synchronized(lock) {
            if (codecFailed) return null
            if (!ensureOpen()) {
                codecFailed = true
                closeInternal()
                return null
            }
            val egl = eglRenderer ?: return null
            val st = surfaceTexture ?: return null
            val dec = decoder ?: return null
            val ex = extractor ?: return null
            val sync = frameSync ?: return null

            val (tw, th) = targetDimensions(displayW, displayH, maxLong)

            try {
                egl.makeCurrent()
                return decodeFrameLocked(targetUs, tw, th, egl, st, dec, ex, sync)
            } catch (_: Throwable) {
                codecFailed = true
                closeInternal()
                return null
            } finally {
                egl.releaseCurrent()
            }
        }
    }

    private fun decodeFrameLocked(
        targetUs: Long,
        tw: Int,
        th: Int,
        egl: EglOffscreenRenderer,
        st: SurfaceTexture,
        dec: MediaCodec,
        ex: MediaExtractor,
        sync: FrameSync,
    ): Bitmap? {
        // Fast path 1: target lies inside our 2-frame sliding window [curr, ahead]
        val curr = currFrame
        val ahead = aheadFrame
        if (curr != null && ahead != null && targetUs >= curr.ptsUs && targetUs <= ahead.ptsUs) {
            val chosen = if (targetUs - curr.ptsUs <= ahead.ptsUs - targetUs) curr else ahead
            resolveForSize(chosen, tw, th, egl, st)?.let { return it }
        }
        // Fast path 2: target equals current frame or is past EOF
        if (curr != null && targetUs >= curr.ptsUs && (eofReached || abs(targetUs - curr.ptsUs) <= 4_000L)) {
            val chosen = if (ahead != null && targetUs >= ahead.ptsUs) ahead else curr
            if (eofReached || abs(targetUs - chosen.ptsUs) <= 4_000L) {
                resolveForSize(chosen, tw, th, egl, st)?.let { return it }
            }
        }
        if (ahead != null && abs(targetUs - ahead.ptsUs) <= 4_000L) {
            resolveForSize(ahead, tw, th, egl, st)?.let { return it }
        }

        // Decide whether we need to seek (first frame, backwards jump, large forward jump, or upsize)
        val maxKnownPts = max(curr?.ptsUs ?: -1L, ahead?.ptsUs ?: -1L)
        val needSeek = !hasDecodedAny ||
            (curr != null && targetUs < curr.ptsUs - BACKWARD_TOLERANCE_US) ||
            (maxKnownPts >= 0L && targetUs > maxKnownPts + SEEK_FORWARD_THRESHOLD_US)

        if (needSeek) {
            ex.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            dec.flush()
            sync.reset()
            inputDone = false
            outputDone = false
            eofReached = false
            currFrame = null
            aheadFrame = null
            latestSurfacePtsUs = -1L
        }

        var idleCount = 0
        val deadlineMs = System.currentTimeMillis() + DECODE_TIMEOUT_MS
        while (!outputDone && System.currentTimeMillis() < deadlineMs) {
            val c = currFrame
            val a = aheadFrame
            if (a != null && a.ptsUs >= targetUs) break
            if (c != null && c.ptsUs >= targetUs && a == null) break

            var progressed = false
            if (!inputDone) {
                val inIdx = dec.dequeueInputBuffer(4_000L)
                if (inIdx >= 0) {
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val sampleSize = ex.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sampleSize, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                    progressed = true
                }
            }

            val outIdx = dec.dequeueOutputBuffer(bufInfo, 4_000L)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = dec.outputFormat
                    val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else rawW
                    val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else rawH
                    if (w > 0 && h > 0 && (w != rawW || h != rawH)) {
                        rawW = w
                        rawH = h
                        updateDisplayDimensions()
                    }
                    progressed = true
                }
                outIdx >= 0 -> {
                    progressed = true
                    idleCount = 0
                    val eos = (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val ptsUs = bufInfo.presentationTimeUs
                    val hasData = bufInfo.size > 0
                    val shouldRender = hasData && (ptsUs >= targetUs - RENDER_WINDOW_US || eos)

                    if (shouldRender) sync.reset()
                    dec.releaseOutputBuffer(outIdx, shouldRender)

                    if (shouldRender && sync.awaitNewImage(800L)) {
                        st.updateTexImage()
                        st.getTransformMatrix(stMatrix)
                        latestSurfacePtsUs = ptsUs
                        hasDecodedAny = true

                        val bmp = readSurfaceToBitmap(egl, stMatrix, tw, th)
                        val decoded = DecodedVideoFrame(ptsUs, bmp)
                        if (currFrame == null) {
                            currFrame = decoded
                        } else if (ptsUs < targetUs) {
                            currFrame = decoded
                            aheadFrame = null
                        } else if (aheadFrame == null) {
                            aheadFrame = decoded
                        } else {
                            currFrame = aheadFrame
                            aheadFrame = decoded
                        }
                    }

                    if (eos) {
                        outputDone = true
                        eofReached = true
                    }
                }
            }

            if (!progressed) {
                idleCount++
                if (idleCount > MAX_IDLE_ITERS) break
            }
        }

        val finalCurr = currFrame
        val finalAhead = aheadFrame
        val chosen = when {
            finalCurr != null && finalAhead != null -> {
                if (abs(targetUs - finalCurr.ptsUs) <= abs(finalAhead.ptsUs - targetUs)) finalCurr else finalAhead
            }
            else -> finalAhead ?: finalCurr
        } ?: return null

        return resolveForSize(chosen, tw, th, egl, st)
    }

    private fun resolveForSize(
        frame: DecodedVideoFrame,
        tw: Int,
        th: Int,
        egl: EglOffscreenRenderer,
        st: SurfaceTexture,
    ): Bitmap? {
        val bmp = frame.bitmap
        if (bmp.isRecycled) return null
        if (bmp.width == tw && bmp.height == th) return bmp
        // If the requested resolution is smaller or equal, a clean downscale preserves exact timestamp without re-decode
        if (tw <= bmp.width && th <= bmp.height) {
            return Bitmap.createScaledBitmap(bmp, tw, th, true)
        }
        // If higher resolution is needed (e.g. play -> pause settle) and SurfaceTexture still holds this frame, re-read at (tw, th)
        if (latestSurfacePtsUs == frame.ptsUs) {
            st.getTransformMatrix(stMatrix)
            val upsized = readSurfaceToBitmap(egl, stMatrix, tw, th)
            if (currFrame === frame) currFrame = DecodedVideoFrame(frame.ptsUs, upsized)
            else if (aheadFrame === frame) aheadFrame = DecodedVideoFrame(frame.ptsUs, upsized)
            return upsized
        }
        return null
    }

    private fun readSurfaceToBitmap(
        egl: EglOffscreenRenderer,
        texMatrix: FloatArray,
        tw: Int,
        th: Int,
    ): Bitmap {
        egl.drawToFbo(texMatrix, rotation, tw, th)
        val needed = tw * th * 4
        var buf = pixelBuf
        if (buf == null || buf.capacity() < needed) {
            buf = ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder())
            pixelBuf = buf
        }
        buf.clear()
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4)
        GLES20.glReadPixels(0, 0, tw, th, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.position(0)
        buf.limit(needed)
        val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return bmp
    }

    private fun ensureOpen(): Boolean {
        if (decoder != null && extractor != null && eglRenderer != null) return true
        val ex = MediaExtractor()
        try {
            ex.setDataSource(path)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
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
            val mime = format.getString(MediaFormat.KEY_MIME) ?: run {
                runCatching { ex.release() }
                return false
            }

            rawW = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
            rawH = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
            rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else -1

            if (rawW <= 0 || rawH <= 0 || rotation < 0) {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(path)
                    if (rawW <= 0) rawW = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    if (rawH <= 0) rawH = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    if (rotation < 0) rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                } catch (_: Throwable) {
                } finally {
                    runCatching { r.release() }
                }
            }
            if (rotation < 0) rotation = 0
            rotation = normalizeRotation(rotation)
            if (rawW <= 0 || rawH <= 0) {
                runCatching { ex.release() }
                return false
            }
            updateDisplayDimensions()

            // Force MediaCodec not to apply container rotation implicitly so our GL quad orientation stays deterministic.
            if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                format.setInteger(MediaFormat.KEY_ROTATION, 0)
            }

            val egl = EglOffscreenRenderer()
            var bound = false
            try {
                egl.makeCurrent()
                bound = true
                egl.initGl()

                val thread = HandlerThread("vydra-vdec-st").apply { start() }
                val sync = FrameSync()
                val st = SurfaceTexture(egl.oesTextureId).apply {
                    setDefaultBufferSize(rawW, rawH)
                    setOnFrameAvailableListener({ sync.markAvailable() }, Handler(thread.looper))
                }
                val surface = Surface(st)
                val codec = createVideoDecoder(mime, format, surface)
                if (codec == null) {
                    runCatching { surface.release() }
                    runCatching { st.release() }
                    runCatching { thread.quitSafely() }
                    egl.release()
                    runCatching { ex.release() }
                    return false
                }

                extractor = ex
                eglRenderer = egl
                stThread = thread
                frameSync = sync
                surfaceTexture = st
                decOutputSurface = surface
                decoder = codec
                inputDone = false
                outputDone = false
                eofReached = false
                hasDecodedAny = false
                latestSurfacePtsUs = -1L
                currFrame = null
                aheadFrame = null
                return true
            } finally {
                if (bound) egl.releaseCurrent()
            }
        } catch (_: Throwable) {
            runCatching { ex.release() }
            closeInternal()
            return false
        }
    }

    private fun updateDisplayDimensions() {
        val (dw, dh) = if (rotation == 90 || rotation == 270) rawH to rawW else rawW to rawH
        displayW = dw.coerceAtLeast(1)
        displayH = dh.coerceAtLeast(1)
    }

    private fun closeInternal() {
        runCatching { decoder?.stop() }
        runCatching { decoder?.release() }
        decoder = null
        runCatching { decOutputSurface?.release() }
        decOutputSurface = null
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        runCatching { stThread?.quitSafely() }
        stThread = null
        runCatching { eglRenderer?.release() }
        eglRenderer = null
        runCatching { extractor?.release() }
        extractor = null
        frameSync = null
        currFrame = null
        aheadFrame = null
        pixelBuf = null
        hasDecodedAny = false
        latestSurfacePtsUs = -1L
    }

    override fun close() {
        synchronized(lock) {
            closeInternal()
        }
    }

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

    companion object {
        internal const val SEEK_FORWARD_THRESHOLD_US = 750_000L
        private const val BACKWARD_TOLERANCE_US = 30_000L
        private const val RENDER_WINDOW_US = 100_000L
        private const val DECODE_TIMEOUT_MS = 1_500L
        private const val MAX_IDLE_ITERS = 250

        internal fun normalizeRotation(deg: Int): Int = ((deg % 360) + 360) % 360

        internal fun targetDimensions(displayW: Int, displayH: Int, maxLong: Int): Pair<Int, Int> {
            val dw = displayW.coerceAtLeast(1)
            val dh = displayH.coerceAtLeast(1)
            val bucket = maxLong.coerceIn(64, 2160)
            val scale = (bucket.toFloat() / max(dw, dh).toFloat()).coerceAtMost(1f)
            val tw = (dw * scale).roundToInt().coerceAtLeast(1)
            val th = (dh * scale).roundToInt().coerceAtLeast(1)
            return tw to th
        }

        private fun createVideoDecoder(
            mime: String,
            format: MediaFormat,
            outputSurface: Surface,
        ): MediaCodec? {
            runCatching {
                val c = MediaCodec.createDecoderByType(mime)
                try {
                    c.configure(format, outputSurface, null, 0)
                    c.start()
                    return c
                } catch (t: Throwable) {
                    runCatching { c.release() }
                    throw t
                }
            }
            val infos = runCatching { MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos }.getOrNull() ?: return null
            for (info in infos) {
                if (info.isEncoder) continue
                if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                val c = runCatching {
                    val codec = MediaCodec.createByCodecName(info.name)
                    try {
                        codec.configure(format, outputSurface, null, 0)
                        codec.start()
                        codec
                    } catch (t: Throwable) {
                        runCatching { codec.release() }
                        throw t
                    }
                }.getOrNull()
                if (c != null) return c
            }
            return null
        }
    }
}

private class EglOffscreenRenderer {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var programId = 0
    var oesTextureId = 0
        private set
    private var fboId = 0
    private var fboTexId = 0
    private var fboW = 0
    private var fboH = 0

    private var posHandle = 0
    private var texHandle = 0
    private var matrixHandle = 0
    private var samplerHandle = 0

    private val quadBuffers: Map<Int, FloatBuffer> = mapOf(
        0 to makeQuad(
            // Bitmap TL(-1,-1), BL(-1,+1), TR(+1,-1), BR(+1,+1)
            floatArrayOf(
                -1f, -1f, 0f, 1f,
                -1f, 1f, 0f, 0f,
                1f, -1f, 1f, 1f,
                1f, 1f, 1f, 0f,
            )
        ),
        90 to makeQuad(
            floatArrayOf(
                -1f, -1f, 0f, 0f,
                -1f, 1f, 1f, 0f,
                1f, -1f, 0f, 1f,
                1f, 1f, 1f, 1f,
            )
        ),
        180 to makeQuad(
            floatArrayOf(
                -1f, -1f, 1f, 0f,
                -1f, 1f, 1f, 1f,
                1f, -1f, 0f, 0f,
                1f, 1f, 0f, 1f,
            )
        ),
        270 to makeQuad(
            floatArrayOf(
                -1f, -1f, 1f, 1f,
                -1f, 1f, 0f, 1f,
                1f, -1f, 1f, 0f,
                1f, 1f, 0f, 0f,
            )
        ),
    )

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
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw MobileException("Unable to find RGB8888 Pbuffer EGL config.")
        }

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw MobileException("Unable to create EGL context.")

        val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], pbufferAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw MobileException("Unable to create EGL Pbuffer surface.")
    }

    fun makeCurrent() {
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw MobileException("eglMakeCurrent failed.")
        }
    }

    fun releaseCurrent() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
        }
    }

    fun initGl() {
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

        val textures = IntArray(2)
        GLES20.glGenTextures(2, textures, 0)
        oesTextureId = textures[0]
        fboTexId = textures[1]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        fboId = fbos[0]
    }

    fun drawToFbo(texMatrix: FloatArray, rotationDeg: Int, width: Int, height: Int) {
        if (fboW != width || fboH != height) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexId)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                width,
                height,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                null,
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER,
                GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,
                fboTexId,
                0,
            )
            fboW = width
            fboH = height
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        }

        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(samplerHandle, 0)
        GLES20.glUniformMatrix4fv(matrixHandle, 1, false, texMatrix, 0)

        val qb = quadBuffers[rotationDeg] ?: quadBuffers.getValue(0)
        qb.position(0)
        GLES20.glEnableVertexAttribArray(posHandle)
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 16, qb)

        qb.position(2)
        GLES20.glEnableVertexAttribArray(texHandle)
        GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 16, qb)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                makeCurrent()
                if (fboId != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
                val texs = intArrayOf(oesTextureId, fboTexId).filter { it != 0 }.toIntArray()
                if (texs.isNotEmpty()) GLES20.glDeleteTextures(texs.size, texs, 0)
                if (programId != 0) GLES20.glDeleteProgram(programId)
                releaseCurrent()
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        programId = 0
        oesTextureId = 0
        fboId = 0
        fboTexId = 0
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    companion object {
        private fun makeQuad(arr: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(arr.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(arr)
                    position(0)
                }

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
