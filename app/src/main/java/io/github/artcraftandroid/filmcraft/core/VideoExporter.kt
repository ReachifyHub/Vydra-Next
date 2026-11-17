package io.github.artcraftandroid.filmcraft.core

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

object VideoExporter {
    private val nextJobId = AtomicLong(1L)
    private val jobs = ConcurrentHashMap<Long, ExportJob>()

    private data class ExportJob(
        @Volatile var status: ExportStatus,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    )

    private class PendingSample(
        val isVideo: Boolean,
        val data: ByteBuffer,
        val info: MediaCodec.BufferInfo,
    )

    fun plan(snap: ProjectSnapshot, settings: ExportSettings): ExportPlan {
        val shortSide = settings.shortSide.toInt().coerceIn(240, 2160)
        val wSrc = snap.width.coerceAtLeast(2)
        val hSrc = snap.height.coerceAtLeast(2)
        val scale = shortSide.toDouble() / min(wSrc, hSrc).toDouble()
        val w = even(((wSrc * scale)).roundToInt()).coerceAtLeast(16)
        val h = even(((hSrc * scale)).roundToInt()).coerceAtLeast(16)

        val pixels = w.toDouble() * h.toDouble()
        val baseBps = pixels * settings.fps.toDouble().coerceIn(12.0, 60.0) * when (settings.quality) {
            ExportQuality.LOW -> 0.08
            ExportQuality.MEDIUM -> 0.14
            ExportQuality.HIGH -> 0.24
        }
        val videoKbps = (baseBps / 1000.0).roundToInt().coerceIn(500, 45_000)
        val totalKbps = videoKbps + 128
        val secs = max(1.0, snap.duration().toDouble() / TPS)
        val bytes = ((totalKbps * 1000.0 / 8.0) * secs).toLong().coerceAtLeast(10_000L)
        return ExportPlan(
            width = w.toUInt(),
            height = h.toUInt(),
            bitrateKbps = videoKbps.toUInt(),
            estimatedBytes = bytes.toULong(),
        )
    }

    fun startExport(store: ProjectStore, outPath: String, settings: ExportSettings): Long {
        val jobId = nextJobId.getAndIncrement()
        val snap = store.snapshot.copyDeep()
        val job = ExportJob(ExportStatus(0.0, finished = false, error = null, path = outPath))
        jobs[jobId] = job

        Thread({
            try {
                runExport(snap, store.revision, outPath, settings, job)
                if (job.cancelled.get()) {
                    File(outPath).delete()
                    job.status = ExportStatus(1.0, finished = true, error = "cancelled", path = outPath)
                } else {
                    job.status = ExportStatus(1.0, finished = true, error = null, path = outPath)
                }
            } catch (e: Exception) {
                File(outPath).delete()
                val msg = if (job.cancelled.get()) "cancelled" else (e.message ?: "Export failed.")
                job.status = ExportStatus(1.0, finished = true, error = msg, path = outPath)
            }
        }, "filmcraft-export-$jobId").start()

        return jobId
    }

    fun exportStatus(jobId: Long): ExportStatus =
        jobs[jobId]?.status ?: ExportStatus(1.0, finished = true, error = "Unknown export job.", path = "")

    fun cancelExport(jobId: Long) {
        jobs[jobId]?.cancelled?.set(true)
    }

    private fun runExport(
        snap: ProjectSnapshot,
        rev: Long,
        outPath: String,
        settings: ExportSettings,
        job: ExportJob,
    ) {
        val dur = snap.duration()
        if (dur <= 0L) throw MobileException("Nothing on the timeline to export.")
        File(outPath).parentFile?.mkdirs()
        File(outPath).delete()

        val plan = plan(snap, settings)
        val width = plan.width.toInt()
        val height = plan.height.toInt()
        val fps = settings.fps.toInt().coerceIn(12, 60)
        val bitrateBps = plan.bitrateKbps.toInt() * 1000
        val sampleRate = snap.sampleRate.coerceIn(8000, 48_000)

        val renderer = Renderer(snap, rev)
        val totalFrames = max(1L, ((dur.toDouble() / TPS) * fps).roundToLong()).toInt()
        val frameTickStep = TPS / fps

        val videoFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val audioFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }

        val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        vCodec.configure(videoFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = vCodec.createInputSurface()
        val eglSurface = EglBitmapSurface(inputSurface, width, height)
        vCodec.start()

        aCodec.configure(audioFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aCodec.start()

        val muxer = MediaMuxer(outPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var videoTrack = -1
        var audioTrack = -1
        var muxerStarted = false
        var muxerStoppedCleanly = false
        var wroteVideoSamples = 0
        var wroteAudioSamples = 0
        var lastVideoPtsUs = -1L
        var lastAudioPtsUs = -1L
        val pendingSamples = ArrayList<PendingSample>()

        val vInfo = MediaCodec.BufferInfo()
        val aInfo = MediaCodec.BufferInfo()
        var vDone = false
        var aDone = false
        var vEosSignaled = false

        val totalAudioSamples = max(1024L, ((dur.toDouble() / TPS) * sampleRate).roundToLong())
        var audioSampleCursor = 0L
        var aInputEos = false
        var frameIdx = 0

        try {
            val maxSide = max(width, height).toUInt()
            var reusableBmp: Bitmap? = null

            fun cloneInfo(src: MediaCodec.BufferInfo): MediaCodec.BufferInfo =
                MediaCodec.BufferInfo().apply {
                    set(0, src.size, src.presentationTimeUs, src.flags)
                }

            fun writeSampleToMuxer(isVideo: Boolean, data: ByteBuffer, info: MediaCodec.BufferInfo) {
                if (info.size <= 0) return
                val fixedPts = if (isVideo) {
                    val p = max(info.presentationTimeUs, lastVideoPtsUs + 1L)
                    lastVideoPtsUs = p
                    p
                } else {
                    val p = max(info.presentationTimeUs, lastAudioPtsUs + 1L)
                    lastAudioPtsUs = p
                    p
                }
                val writeInfo = MediaCodec.BufferInfo().apply {
                    set(info.offset, info.size, fixedPts, info.flags)
                }
                if (isVideo) {
                    muxer.writeSampleData(videoTrack, data, writeInfo)
                    wroteVideoSamples++
                } else {
                    muxer.writeSampleData(audioTrack, data, writeInfo)
                    wroteAudioSamples++
                }
            }

            fun tryStartMuxer() {
                if (!muxerStarted && videoTrack >= 0 && audioTrack >= 0) {
                    muxer.start()
                    muxerStarted = true
                    for (sample in pendingSamples) {
                        writeSampleToMuxer(sample.isVideo, sample.data, sample.info)
                    }
                    pendingSamples.clear()
                }
            }

            fun queueOrWrite(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                if (muxerStarted) {
                    writeSampleToMuxer(isVideo, buf, info)
                } else {
                    val copy = ByteBuffer.allocateDirect(info.size)
                    copy.put(buf)
                    copy.flip()
                    pendingSamples.add(PendingSample(isVideo, copy, cloneInfo(info)))
                }
            }

            fun drainVideo(signalEos: Boolean, timeoutUs: Long) {
                if (signalEos && !vEosSignaled) {
                    vCodec.signalEndOfInputStream()
                    vEosSignaled = true
                }
                while (!vDone) {
                    val outIdx = vCodec.dequeueOutputBuffer(vInfo, timeoutUs)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (videoTrack < 0) {
                                videoTrack = muxer.addTrack(vCodec.outputFormat)
                                tryStartMuxer()
                            }
                        }
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx >= 0 -> {
                            val buf = vCodec.getOutputBuffer(outIdx)
                            if (buf != null && (vInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && vInfo.size > 0) {
                                queueOrWrite(isVideo = true, buf = buf, info = vInfo)
                            }
                            vCodec.releaseOutputBuffer(outIdx, false)
                            if ((vInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                vDone = true
                                break
                            }
                        }
                        else -> break
                    }
                }
            }

            fun pumpAudio(timeoutUs: Long) {
                while (!aInputEos) {
                    val inIdx = aCodec.dequeueInputBuffer(timeoutUs)
                    if (inIdx < 0) break
                    val inBuf = aCodec.getInputBuffer(inIdx)!!
                    inBuf.clear()
                    if (audioSampleCursor >= totalAudioSamples) {
                        val ptsUs = (audioSampleCursor * 1_000_000L) / sampleRate
                        aCodec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        aInputEos = true
                    } else {
                        val maxChunkByBuf = max(1, inBuf.remaining() / 4)
                        val chunkSamples = minOf(1024L, maxChunkByBuf.toLong(), totalAudioSamples - audioSampleCursor).toInt()
                        val floatBytes = renderer.mix(audioSampleCursor, chunkSamples.toUInt())
                        val fb = ByteBuffer.wrap(floatBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                        val sb = inBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val sampleValues = chunkSamples * 2
                        for (k in 0 until sampleValues) {
                            val s = (fb.get().coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                            sb.put(s)
                        }
                        val ptsUs = (audioSampleCursor * 1_000_000L) / sampleRate
                        aCodec.queueInputBuffer(inIdx, 0, sampleValues * 2, ptsUs, 0)
                        audioSampleCursor += chunkSamples
                    }
                }
                while (!aDone) {
                    val outIdx = aCodec.dequeueOutputBuffer(aInfo, timeoutUs)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (audioTrack < 0) {
                                audioTrack = muxer.addTrack(aCodec.outputFormat)
                                tryStartMuxer()
                            }
                        }
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx >= 0 -> {
                            val buf = aCodec.getOutputBuffer(outIdx)
                            if (buf != null && (aInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && aInfo.size > 0) {
                                queueOrWrite(isVideo = false, buf = buf, info = aInfo)
                            }
                            aCodec.releaseOutputBuffer(outIdx, false)
                            if ((aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                aDone = true
                                break
                            }
                        }
                        else -> break
                    }
                }
            }

            while (frameIdx < totalFrames && !job.cancelled.get()) {
                val timeTicks = frameIdx * frameTickStep
                val rendered = renderer.frame(timeTicks, maxSide, draft = false, cancel = null)
                val rw = rendered.width.toInt()
                val rh = rendered.height.toInt()
                val bmp = if (reusableBmp != null && reusableBmp.width == rw && reusableBmp.height == rh) {
                    reusableBmp
                } else {
                    reusableBmp?.recycle()
                    Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888).also { reusableBmp = it }
                }
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(rendered.rgba))

                val ptsNs = (frameIdx.toLong() * 1_000_000_000L) / fps
                eglSurface.drawBitmap(bmp, ptsNs)

                drainVideo(signalEos = false, timeoutUs = 0L)
                pumpAudio(timeoutUs = 0L)

                frameIdx++
                job.status = ExportStatus(
                    progress = (frameIdx.toDouble() / totalFrames.toDouble()).coerceIn(0.0, 0.94),
                    finished = false,
                    error = null,
                    path = outPath,
                )
            }

            reusableBmp?.recycle()
            if (!job.cancelled.get()) {
                drainVideo(signalEos = true, timeoutUs = 10_000L)
                val deadlineMs = System.currentTimeMillis() + 60_000L
                while ((!vDone || !aDone) && System.currentTimeMillis() < deadlineMs && !job.cancelled.get()) {
                    if (!vDone) drainVideo(signalEos = false, timeoutUs = 10_000L)
                    if (!aDone) pumpAudio(timeoutUs = 10_000L)
                }
                if (!muxerStarted) {
                    throw MobileException("Could not initialize video/audio tracks for export.")
                }
                if (wroteVideoSamples == 0 || wroteAudioSamples == 0) {
                    throw MobileException("Export produced an incomplete media stream.")
                }
                muxer.stop()
                muxerStoppedCleanly = true
            }
        } finally {
            runCatching { eglSurface.release() }
            runCatching { inputSurface.release() }
            runCatching { vCodec.stop() }
            runCatching { vCodec.release() }
            runCatching { aCodec.stop() }
            runCatching { aCodec.release() }
            if (muxerStarted && !muxerStoppedCleanly && wroteVideoSamples > 0 && wroteAudioSamples > 0) {
                runCatching { muxer.stop() }
            }
            runCatching { muxer.release() }
        }
    }

    private fun even(v: Int): Int = ((v + 1) / 2 * 2)
}

/**
 * Renders bitmaps onto a MediaCodec input [Surface] via OpenGL ES 2.0 and EGL14 so every video
 * frame carries its exact timeline presentation timestamp.
 */
private class EglBitmapSurface(
    surface: Surface,
    private val width: Int,
    private val height: Int,
) {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val programId: Int
    private val textureId: Int
    private val posHandle: Int
    private val texHandle: Int
    private val samplerHandle: Int

    private val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            // x, y, u, v (bitmap top row is v=0 at GL top y=+1)
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 1f,
                    1f, -1f, 1f, 1f,
                    -1f, 1f, 0f, 0f,
                    1f, 1f, 1f, 0f,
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
        samplerHandle = GLES20.glGetUniformLocation(programId, "uTex")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    fun drawBitmap(bmp: Bitmap, presentationTimeNs: Long) {
        makeCurrent()
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        GLES20.glUniform1i(samplerHandle, 0)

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

    private fun makeCurrent() {
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw MobileException("eglMakeCurrent failed.")
        }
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
                GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                GLES20.glDeleteProgram(programId)
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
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
                "varying vec2 vTex;\n" +
                "void main() {\n" +
                "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
                "  vTex = aTex;\n" +
                "}\n"
        private const val FRAGMENT_SHADER =
            "precision mediump float;\n" +
                "varying vec2 vTex;\n" +
                "uniform sampler2D uTex;\n" +
                "void main() {\n" +
                "  gl_FragColor = texture2D(uTex, vTex);\n" +
                "}\n"
    }
}
