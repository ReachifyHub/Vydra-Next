package boostlyte.vydra.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class Renderer(
    private val snapshot: ProjectSnapshot,
    private val rev: Long,
    private val useProxy: Boolean = true,
) {
    fun revision(): ULong = rev.toULong()

    fun sampleRate(): UInt = snapshot.sampleRate.coerceIn(8000, 192_000).toUInt()

    fun frame(time: Long, maxSide: UInt, draft: Boolean, cancel: CancelToken?): Frame {
        val outBmp = renderBitmap(time, maxSide, draft, cancel, reuse = null)
        return FrameUtils.bitmapToFrame(outBmp, time, recycle = true)
    }

    fun renderBitmap(
        time: Long,
        maxSide: UInt,
        draft: Boolean,
        cancel: CancelToken?,
        reuse: Bitmap? = null,
    ): Bitmap {
        if (cancel?.isCancelled() == true) throw MobileException("cancelled")
        val (outW, outH) = scaledDimensions(snapshot.width, snapshot.height, maxSide.toInt())
        val canReuse = reuse != null && !reuse.isRecycled && reuse.isMutable && reuse.width == outW && reuse.height == outH
        val outBmp = if (canReuse) {
            reuse!!.also { it.eraseColor(Color.BLACK) }
        } else {
            Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.BLACK) }
        }
        val canvas = Canvas(outBmp)
        val sx = outW.toFloat() / snapshot.width.coerceAtLeast(1)

        // 0. Canvas background
        val main = snapshot.videoLanes.firstOrNull()
        drawCanvasBackground(canvas, main, time, outW, outH, maxSide.toInt(), draft)

        // 1. Main track (lane 0) + transitions
        if (main != null) {
            renderMainLane(canvas, main, time, outW, outH, sx, draft, cancel)
        }

        // 2. Overlay video/image/text lanes bottom-to-top (index 1..)
        for (li in 1 until snapshot.videoLanes.size) {
            if (cancel?.isCancelled() == true) {
                if (!canReuse) outBmp.recycle()
                throw MobileException("cancelled")
            }
            val lane = snapshot.videoLanes[li]
            for (c in lane.clips) {
                if (time >= c.start && time < c.end) {
                    if (c.kind == ClipKind.ADJUSTMENT) {
                        applyAdjustmentOverlay(outBmp, c, time)
                    } else {
                        renderOverlayClip(canvas, c, time, outW, outH, sx, draft)
                    }
                }
            }
        }

        // 3. Burn-in captions
        snapshot.captionTrack?.let { ct ->
            val active = ct.captions.firstOrNull { time >= it.start && time < it.end }
            if (active != null && active.text.isNotBlank()) {
                drawCaption(canvas, active, ct.transcript, ct.look, time, outW, outH)
            }
        }

        return outBmp
    }

    private fun drawCanvasBackground(
        canvas: Canvas,
        main: VideoLaneRecord?,
        time: Long,
        outW: Int,
        outH: Int,
        maxSide: Int,
        draft: Boolean,
    ) {
        val bg = snapshot.canvasBg
        when (bg.mode) {
            CanvasBgMode.BLACK -> Unit
            CanvasBgMode.COLOR -> canvas.drawColor(bg.color.toInt())
            CanvasBgMode.GRADIENT -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(
                        0f, 0f, outW * 0.35f, outH.toFloat(),
                        bg.color.toInt(), bg.color2.toInt(),
                        Shader.TileMode.CLAMP,
                    )
                }
                canvas.drawRect(0f, 0f, outW.toFloat(), outH.toFloat(), paint)
            }
            CanvasBgMode.BLUR -> {
                val clip = main?.clips?.firstOrNull { time >= it.start && time < it.end }
                    ?: main?.transitions?.firstOrNull { time >= it.start && time < it.start + it.duration }?.let { tr ->
                        (tr.from ?: tr.to)?.let { id -> main.clips.firstOrNull { it.id == id } }
                    }
                val src = clip?.let { loadClipSourceBitmap(it, time, (maxSide / 3).coerceIn(64, 320), draft, sequential = false) }
                if (src != null) {
                    // Cover-crop src to canvas aspect before blurring
                    val srcAspect = src.width.toFloat() / src.height.coerceAtLeast(1)
                    val dstAspect = outW.toFloat() / outH.coerceAtLeast(1)
                    val cw: Int
                    val ch: Int
                    val cx0: Int
                    val cy0: Int
                    if (srcAspect > dstAspect) {
                        ch = src.height
                        cw = (ch * dstAspect).roundToInt().coerceIn(1, src.width)
                        cx0 = (src.width - cw) / 2
                        cy0 = 0
                    } else {
                        cw = src.width
                        ch = (cw / dstAspect).roundToInt().coerceIn(1, src.height)
                        cx0 = 0
                        cy0 = (src.height - ch) / 2
                    }
                    val cropped = if (cx0 > 0 || cy0 > 0 || cw != src.width || ch != src.height) {
                        Bitmap.createBitmap(src, cx0, cy0, cw, ch)
                    } else null
                    val blurred = PixelEffects.blurBitmap(
                        cropped ?: src,
                        bg.blur.toFloat(),
                        outW,
                        outH,
                        recycleInput = cropped != null,
                    )
                    canvas.drawBitmap(blurred, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
                    blurred.recycle()
                }
            }
        }
    }

    fun thumbnail(item: ULong, time: Long, maxSide: UInt, cancel: CancelToken?): Frame {
        if (cancel?.isCancelled() == true) throw MobileException("cancelled")
        val rec = snapshot.items[item.toLong()] ?: throw MobileException("Media item not found.")
        val side = maxSide.toInt().coerceIn(32, 512)
        val srcBmp: Bitmap? = when (rec.kind) {
            ClipKind.IMAGE -> RenderCaches.getStillBitmap(rec.path, side)
            ClipKind.VIDEO -> RenderCaches.getVideoFrame(resolveVideoPath(rec, draft = true), time, side, draft = true, sequential = false)
            else -> null
        }
        if (srcBmp == null) {
            val empty = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            Canvas(empty).drawColor(Color.BLACK)
            return FrameUtils.bitmapToFrame(empty, time, recycle = true)
        }
        val (tw, th) = scaledDimensions(srcBmp.width, srcBmp.height, side)
        val scaled = Bitmap.createScaledBitmap(srcBmp, tw, th, true)
        return FrameUtils.bitmapToFrame(scaled, time, recycle = true)
    }

    fun mix(start: Long, frames: UInt): ByteArray {
        val count = frames.toInt().coerceIn(0, 1_440_000)
        val outBytes = ByteArray(count * 8) // 2 float channels * 4 bytes
        if (count == 0) return outBytes

        val rate = snapshot.sampleRate.coerceIn(8000, 192_000)
        val outBuf = FloatArray(count * 2)
        val ticksPerSample = TPS / rate

        // Gather all audible clips across video lanes (not muted & hasAudio) + all audio lanes
        val allClips = mutableListOf<ClipRecord>()
        for (lane in snapshot.videoLanes) {
            for (c in lane.clips) {
                val item = snapshot.items[c.itemId]
                if (!c.muted && item?.hasAudio == true && item.path.isNotEmpty() && c.kind == ClipKind.VIDEO) {
                    allClips += c
                }
            }
        }
        for (lane in snapshot.audioLanes) {
            for (c in lane.clips) {
                val item = snapshot.items[c.itemId]
                if (!c.muted && item != null && item.path.isNotEmpty()) {
                    allClips += c
                }
            }
        }

        val winStartTick = start * ticksPerSample
        val winEndTick = (start + count) * ticksPerSample

        for (c in allClips) {
            if (c.end <= winStartTick || c.start >= winEndTick) continue
            val item = snapshot.items[c.itemId] ?: continue
            val audio = RenderCaches.getAudioSource(item.path, rate) ?: continue
            val chunkFrames = audio.chunkFrames.toLong().coerceAtLeast(1L)
            var cachedChunkIdx = -1L
            var cachedChunk: FloatArray? = null

            fun readStereoFrame(frameIdx: Long): Pair<Float, Float> {
                if (frameIdx < 0L) return 0f to 0f
                val ci = frameIdx / chunkFrames
                if (ci != cachedChunkIdx) {
                    cachedChunkIdx = ci
                    cachedChunk = audio.getChunk(ci)
                }
                val chunk = cachedChunk ?: return 0f to 0f
                val localIdx = (frameIdx - ci * chunkFrames).toInt()
                val validFrames = chunk.size / 2
                if (localIdx < 0 || localIdx >= validFrames) return 0f to 0f
                return chunk[localIdx * 2] to chunk[localIdx * 2 + 1]
            }

            val clipStartSample = c.start / ticksPerSample
            val clipEndSample = c.end / ticksPerSample

            val firstIdx = max(0L, clipStartSample - start).toInt()
            val lastIdx = min(count.toLong(), clipEndSample - start).toInt()
            val activeFrames = (lastIdx - firstIdx).coerceAtLeast(0)
            if (activeFrames == 0) continue

            val hasFx = c.audioEffect.isActive
            if (c.denoise > 0.005 || hasFx) {
                val maxPastFrames = max(0L, (start + firstIdx) - clipStartSample)
                val wantedWarmup = max(
                    if (c.denoise > 0.005) AudioDenoiser.WARMUP_FRAMES else 0,
                    if (hasFx) VoiceAudioProcessor.WARMUP_FRAMES else 0,
                )
                val warmup = min(wantedWarmup.toLong(), maxPastFrames).toInt()
                val totalWin = warmup + activeFrames
                val winBuf = FloatArray(totalWin * 2)
                for (j in 0 until totalWin) {
                    val sampleTick = (start + firstIdx - warmup + j) * ticksPerSample
                    val relTick = sampleTick - c.start
                    if (relTick < 0L || sampleTick >= c.end) continue
                    val srcTick = c.sourceIn + SpeedCurveMath.sourceOffsetTicks(relTick, c.duration, c.speed, c.speedCurve)
                    val srcPos = (srcTick.toDouble() / TPS) * rate
                    val s0 = srcPos.toLong().coerceAtLeast(0L)
                    val s1 = s0 + 1L
                    val frac = (srcPos - s0).toFloat()
                    val (l0, r0) = readStereoFrame(s0)
                    val (l1, r1) = readStereoFrame(s1)
                    winBuf[j * 2] = l0 * (1f - frac) + l1 * frac
                    winBuf[j * 2 + 1] = r0 * (1f - frac) + r1 * frac
                }
                if (c.denoise > 0.005) {
                    AudioDenoiser.processInPlace(winBuf, totalWin, rate, c.denoise)
                }
                if (hasFx) {
                    VoiceAudioProcessor.processInPlace(winBuf, totalWin, rate, c.audioEffect)
                }
                for (k in 0 until activeFrames) {
                    val outI = firstIdx + k
                    val sampleTick = (start + outI) * ticksPerSample
                    val relTick = sampleTick - c.start
                    var gain = TimelineEdits.effectiveVolumeAt(c.volume, c.volumeKeyframes, relTick).toFloat()
                    if (c.fadeIn > 0L && relTick < c.fadeIn) {
                        gain *= (relTick.toFloat() / c.fadeIn.toFloat()).coerceIn(0f, 1f)
                    }
                    val remTick = c.end - sampleTick
                    if (c.fadeOut > 0L && remTick < c.fadeOut) {
                        gain *= (remTick.toFloat() / c.fadeOut.toFloat()).coerceIn(0f, 1f)
                    }
                    val wi = (warmup + k) * 2
                    outBuf[outI * 2] += winBuf[wi] * gain
                    outBuf[outI * 2 + 1] += winBuf[wi + 1] * gain
                }
            } else {
                for (i in firstIdx until lastIdx) {
                    val sampleTick = (start + i) * ticksPerSample
                    val relTick = sampleTick - c.start
                    var gain = TimelineEdits.effectiveVolumeAt(c.volume, c.volumeKeyframes, relTick).toFloat()
                    if (c.fadeIn > 0L && relTick < c.fadeIn) {
                        gain *= (relTick.toFloat() / c.fadeIn.toFloat()).coerceIn(0f, 1f)
                    }
                    val remTick = c.end - sampleTick
                    if (c.fadeOut > 0L && remTick < c.fadeOut) {
                        gain *= (remTick.toFloat() / c.fadeOut.toFloat()).coerceIn(0f, 1f)
                    }
                    val srcTick = c.sourceIn + SpeedCurveMath.sourceOffsetTicks(relTick, c.duration, c.speed, c.speedCurve)
                    val srcPos = (srcTick.toDouble() / TPS) * rate
                    val s0 = srcPos.toLong().coerceAtLeast(0L)
                    val s1 = s0 + 1L
                    val frac = (srcPos - s0).toFloat()
                    val (l0, r0) = readStereoFrame(s0)
                    val (l1, r1) = readStereoFrame(s1)
                    val l = l0 * (1f - frac) + l1 * frac
                    val r = r0 * (1f - frac) + r1 * frac
                    outBuf[i * 2] += l * gain
                    outBuf[i * 2 + 1] += r * gain
                }
            }
        }

        // Soft clip & pack little-endian floats
        val bb = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in outBuf.indices) {
            val v = outBuf[i]
            val clamped = when {
                v > 1f -> 1f - 0.1f / (1f + v)
                v < -1f -> -1f + 0.1f / (1f - v)
                else -> v
            }.coerceIn(-1f, 1f)
            bb.putFloat(clamped)
        }
        return outBytes
    }

    fun lookPreview(
        clip: ULong,
        filter: String,
        filterAmount: Double,
        effect: String,
        effectAmount: Double,
        time: Long,
        maxSide: UInt,
    ): Frame {
        val loc = snapshot.let { s ->
            s.videoLanes.firstNotNullOfOrNull { l -> l.clips.firstOrNull { it.id == clip.toLong() } }
        } ?: throw MobileException("Clip not found.")
        val side = maxSide.toInt().coerceIn(32, 320)
        val raw = loadClipSourceBitmap(loc, time, side, draft = true, sequential = false)
            ?: Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).also { Canvas(it).drawColor(Color.DKGRAY) }
        val cropped = cropBitmapIfNeeded(raw, loc, recycleInput = false)
        val (tw, th) = scaledDimensions(cropped.width, cropped.height, side)
        var work = Bitmap.createScaledBitmap(cropped, tw, th, true)
        if (cropped !== raw) cropped.recycle()
        if (!loc.adjust.isIdentity) {
            work = PixelEffects.applyAdjust(work, loc.adjust, recycleInput = true)
        }
        if (filter.isNotEmpty()) {
            work = PixelEffects.applyFilter(work, filter, filterAmount, recycleInput = true)
        }
        if (effect.isNotEmpty()) {
            val sec = ((time - loc.start).coerceAtLeast(0L).toDouble() / TPS)
            work = PixelEffects.applyEffect(work, effect, effectAmount, sec, recycleInput = true)
        }
        return FrameUtils.bitmapToFrame(work, time, recycle = true)
    }

    fun rawClipPreview(clip: ULong, time: Long, maxSide: UInt): Frame {
        val loc = snapshot.let { s ->
            s.videoLanes.firstNotNullOfOrNull { l -> l.clips.firstOrNull { it.id == clip.toLong() } }
        } ?: throw MobileException("Clip not found.")
        val side = maxSide.toInt().coerceIn(32, 480)
        val raw = loadClipSourceBitmap(loc, time, side, draft = true, sequential = false)
            ?: Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).also { Canvas(it).drawColor(Color.DKGRAY) }
        val cropped = cropBitmapIfNeeded(raw, loc, recycleInput = false)
        val (tw, th) = scaledDimensions(cropped.width, cropped.height, side)
        val work = Bitmap.createScaledBitmap(cropped, tw, th, true)
        if (cropped !== raw) cropped.recycle()
        return FrameUtils.bitmapToFrame(work, time, recycle = true)
    }

    fun sampleClipColor(clip: ULong, time: Long, normX: Double, normY: Double): UInt? {
        val loc = snapshot.let { s ->
            s.videoLanes.firstNotNullOfOrNull { l -> l.clips.firstOrNull { it.id == clip.toLong() } }
        } ?: return null
        val raw = loadClipSourceBitmap(loc, time, 320, draft = true, sequential = false) ?: return null
        val cropped = cropBitmapIfNeeded(raw, loc, recycleInput = false)
        val px = (normX.coerceIn(0.0, 1.0) * (cropped.width - 1)).roundToInt().coerceIn(0, cropped.width - 1)
        val py = (normY.coerceIn(0.0, 1.0) * (cropped.height - 1)).roundToInt().coerceIn(0, cropped.height - 1)
        val col = cropped.getPixel(px, py)
        if (cropped !== raw) cropped.recycle()
        return (col.toUInt() or 0xFF000000u)
    }

    fun transitionPreview(
        from: ULong?,
        to: ULong?,
        preset: String,
        seconds: Double,
        maxSide: UInt,
    ): Frame {
        val main = snapshot.videoLanes.firstOrNull() ?: throw MobileException("No main track.")
        val fClip = from?.let { id -> main.clips.firstOrNull { it.id == id.toLong() } }
        val tClip = to?.let { id -> main.clips.firstOrNull { it.id == id.toLong() } }
        val side = maxSide.toInt().coerceIn(48, 320)
        val (w, h) = scaledDimensions(snapshot.width, snapshot.height, side)

        val bmpA = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmpA).apply {
            drawColor(Color.BLACK)
            if (fClip != null) drawFittedClipFrame(this, fClip, (fClip.end - snapshot.frameDuration()).coerceAtLeast(fClip.start), w, h, true)
        }
        val bmpB = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmpB).apply {
            drawColor(Color.BLACK)
            if (tClip != null) drawFittedClipFrame(this, tClip, tClip.start, w, h, true)
        }

        val out = if (preset.isEmpty()) bmpB else PixelEffects.applyTransition(bmpA, bmpB, preset, 0.45f)
        bmpA.recycle()
        if (out !== bmpB) bmpB.recycle()
        return FrameUtils.bitmapToFrame(out, 0L, recycle = true)
    }

    fun peaks(item: ULong, from: Long, to: Long, buckets: UInt): List<Float> {
        val count = buckets.toInt().coerceIn(0, RenderCaches.maxPeakBuckets())
        if (count == 0 || to <= from) return List(count) { 0f }
        return peaksOrNull(item, from, to, count.toUInt()) ?: List(count) { 0f }
    }

    internal fun peaksOrNull(item: ULong, from: Long, to: Long, buckets: UInt): List<Float>? {
        val count = buckets.toInt().coerceIn(0, RenderCaches.maxPeakBuckets())
        if (count == 0 || to <= from) return List(count) { 0f }
        val rec = snapshot.items[item.toLong()] ?: return List(count) { 0f }
        if (rec.path.isEmpty() || !rec.hasAudio) return List(count) { 0f }
        return RenderCaches.computePeaksOrNull(rec.path, snapshot.sampleRate, from, to, count)
    }

    private fun renderMainLane(
        canvas: Canvas,
        main: VideoLaneRecord,
        time: Long,
        outW: Int,
        outH: Int,
        scaleToCanvas: Float,
        draft: Boolean,
        cancel: CancelToken?,
    ) {
        // Check cut / intro / outro transitions active at `time`
        val activeTr = main.transitions.firstOrNull { time >= it.start && time < it.start + it.duration }
        if (activeTr != null) {
            val progress = ((time - activeTr.start).toDouble() / activeTr.duration.coerceAtLeast(1L).toDouble()).toFloat().coerceIn(0f, 1f)
            val fillBlack = snapshot.canvasBg.mode == CanvasBgMode.BLACK
            val bmpA = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val ca = Canvas(bmpA).apply { if (fillBlack) drawColor(Color.BLACK) }
            activeTr.from?.let { id ->
                main.clips.firstOrNull { it.id == id }?.let { c ->
                    drawClipTransformed(ca, c, time, outW, outH, scaleToCanvas, draft)
                }
            }
            val bmpB = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val cb = Canvas(bmpB).apply { if (fillBlack) drawColor(Color.BLACK) }
            activeTr.to?.let { id ->
                main.clips.firstOrNull { it.id == id }?.let { c ->
                    drawClipTransformed(cb, c, time, outW, outH, scaleToCanvas, draft)
                }
            }
            val mixed = PixelEffects.applyTransition(bmpA, bmpB, activeTr.preset, progress)
            canvas.drawBitmap(mixed, 0f, 0f, null)
            bmpA.recycle()
            bmpB.recycle()
            mixed.recycle()
            return
        }

        if (cancel?.isCancelled() == true) throw MobileException("cancelled")
        val clip = main.clips.firstOrNull { time >= it.start && time < it.end } ?: return
        drawClipTransformed(canvas, clip, time, outW, outH, scaleToCanvas, draft)
    }

    private fun applyAdjustmentOverlay(outBmp: Bitmap, c: ClipRecord, time: Long) {
        if (c.adjust.isIdentity && c.filter.isEmpty() && c.effect.isEmpty()) return
        val relTicks = (time - c.start).coerceAtLeast(0L)
        val effOpacity = TimelineEdits.effectiveVisualOpacityAt(c.opacity, c.visualKeyframes, relTicks)
        if (effOpacity <= 0.001) return
        val anim = PresetsCatalog.computeClipAnimation(
            animIn = c.animIn,
            animInDuration = c.animInDuration,
            animOut = c.animOut,
            animOutDuration = c.animOutDuration,
            relTimeTicks = relTicks,
            clipDurationTicks = c.duration,
        )
        val effectiveAlpha = (effOpacity.coerceIn(0.0, 1.0) * anim.alpha).coerceIn(0.0, 1.0)
        if (effectiveAlpha <= 0.001) return

        var work = outBmp
        var ownsWork = false
        if (!c.adjust.isIdentity) {
            val adjusted = PixelEffects.applyAdjust(work, c.adjust, recycleInput = ownsWork)
            if (adjusted !== work) ownsWork = true
            work = adjusted
        }
        if (c.filter.isNotEmpty()) {
            val filtered = PixelEffects.applyFilter(work, c.filter, c.filterAmount, recycleInput = ownsWork)
            if (filtered !== work) ownsWork = true
            work = filtered
        }
        if (c.effect.isNotEmpty()) {
            val sec = relTicks.toDouble() / TPS
            val effected = PixelEffects.applyEffect(work, c.effect, c.effectAmount, sec, recycleInput = ownsWork)
            if (effected !== work) ownsWork = true
            work = effected
        }
        if (ownsWork && work !== outBmp) {
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                alpha = (effectiveAlpha * 255).roundToInt().coerceIn(0, 255)
            }
            Canvas(outBmp).drawBitmap(work, 0f, 0f, paint)
            work.recycle()
        }
    }

    private fun renderOverlayClip(
        canvas: Canvas,
        c: ClipRecord,
        time: Long,
        outW: Int,
        outH: Int,
        scaleToCanvas: Float,
        draft: Boolean,
    ) {
        when (c.kind) {
            ClipKind.TEXT -> drawTextClip(canvas, c, time, outW, outH, scaleToCanvas)
            ClipKind.STICKER -> drawStickerClip(canvas, c, time, outW, outH, scaleToCanvas)
            else -> drawClipTransformed(canvas, c, time, outW, outH, scaleToCanvas, draft)
        }
    }

    private fun drawStickerClip(
        canvas: Canvas,
        c: ClipRecord,
        time: Long,
        outW: Int,
        outH: Int,
        scaleToCanvas: Float,
    ) {
        val relTicks = (time - c.start).coerceAtLeast(0L)
        val eff = TimelineEdits.effectiveTransformAt(snapshot, c, relTicks)
        if (eff.opacity <= 0.001) return
        val anim = PresetsCatalog.computeClipAnimation(
            animIn = c.animIn,
            animInDuration = c.animInDuration,
            animOut = c.animOut,
            animOutDuration = c.animOutDuration,
            relTimeTicks = relTicks,
            clipDurationTicks = c.duration,
        )
        val effectiveAlpha = (eff.opacity.coerceIn(0.0, 1.0) * anim.alpha).coerceIn(0.0, 1.0)
        if (effectiveAlpha <= 0.001) return

        val (baseW, baseH) = TimelineEdits.baseClipBox(snapshot, c)
        val sizePx = (min(baseW, baseH) * scaleToCanvas).toFloat().coerceAtLeast(12f)
        val cx = (eff.posX * scaleToCanvas).toFloat() + anim.offsetXFrac * outW
        val cy = (eff.posY * scaleToCanvas).toFloat() + anim.offsetYFrac * outH

        val layerSave = if (effectiveAlpha < 0.995 || c.blendMode != BlendModeKind.NORMAL) {
            val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                alpha = (effectiveAlpha * 255).roundToInt()
                PixelEffects.applyBlendMode(this, c.blendMode)
            }
            canvas.saveLayer(0f, 0f, outW.toFloat(), outH.toFloat(), layerPaint)
        } else {
            canvas.save()
        }
        canvas.translate(cx, cy)
        canvas.rotate(eff.rotation.toFloat() + anim.rotationDeg)
        val totalScale = eff.scale * anim.scale
        canvas.scale(
            (totalScale * if (c.mirrored) -1.0 else 1.0).toFloat(),
            (totalScale * if (c.flipped) -1.0 else 1.0).toFloat(),
        )
        StickerCatalog.drawSticker(canvas, c.stickerId, c.stickerColor.toInt(), sizePx)
        canvas.restoreToCount(layerSave)
    }

    private fun drawClipTransformed(
        canvas: Canvas,
        c: ClipRecord,
        time: Long,
        outW: Int,
        outH: Int,
        scaleToCanvas: Float,
        draft: Boolean,
    ) {
        val relTicks = (time - c.start).coerceAtLeast(0L)
        val eff = TimelineEdits.effectiveTransformAt(snapshot, c, relTicks)
        if (eff.opacity <= 0.001) return
        val anim = PresetsCatalog.computeClipAnimation(
            animIn = c.animIn,
            animInDuration = c.animInDuration,
            animOut = c.animOut,
            animOutDuration = c.animOutDuration,
            relTimeTicks = relTicks,
            clipDurationTicks = c.duration,
        )
        val effectiveAlpha = (eff.opacity.coerceIn(0.0, 1.0) * anim.alpha).coerceIn(0.0, 1.0)
        if (effectiveAlpha <= 0.001) return

        val progress = (relTicks.toDouble() / c.duration.coerceAtLeast(1L).toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
        val (baseW, baseH) = TimelineEdits.baseClipBox(snapshot, c)
        val bw = (baseW * scaleToCanvas).toFloat().coerceAtLeast(1f)
        val bh = (baseH * scaleToCanvas).toFloat().coerceAtLeast(1f)
        val kb = if (c.motion.isNotEmpty()) {
            PresetsCatalog.computeKenBurnsTransform(
                motionId = c.motion,
                progress = progress,
                baseWidth = bw,
                baseHeight = bh,
                outW = outW.toFloat(),
                outH = outH.toFloat(),
                userScale = eff.scale.toFloat(),
            )
        } else {
            KenBurnsTransform(1f, 0f, 0f)
        }
        val maxTarget = (max(outW, outH) * (eff.scale * kb.scale).coerceIn(0.25, 2.5)).roundToInt().coerceIn(64, 2160)
        val raw = loadClipSourceBitmap(c, time, maxTarget, draft) ?: return
        var processed = cropBitmapIfNeeded(raw, c, recycleInput = false)
        var ownsProcessed = processed !== raw

        if (c.chromaKey.enabled) {
            val keyed = PixelEffects.applyChromaKey(processed, c.chromaKey, recycleInput = ownsProcessed)
            if (keyed !== processed) ownsProcessed = true
            processed = keyed
        }
        if (!c.adjust.isIdentity) {
            val adjusted = PixelEffects.applyAdjust(processed, c.adjust, recycleInput = ownsProcessed)
            if (adjusted !== processed) ownsProcessed = true
            processed = adjusted
        }
        if (c.filter.isNotEmpty()) {
            val filtered = PixelEffects.applyFilter(processed, c.filter, c.filterAmount, recycleInput = ownsProcessed)
            if (filtered !== processed) ownsProcessed = true
            processed = filtered
        }
        if (c.effect.isNotEmpty()) {
            val sec = relTicks.toDouble() / TPS
            val effected = PixelEffects.applyEffect(processed, c.effect, c.effectAmount, sec, recycleInput = ownsProcessed)
            if (effected !== processed) ownsProcessed = true
            processed = effected
        }
        if (c.mask.shape != MaskShape.NONE) {
            val masked = PixelEffects.applyMask(processed, c.mask, recycleInput = ownsProcessed)
            if (masked !== processed) ownsProcessed = true
            processed = masked
        }

        val cx = (eff.posX * scaleToCanvas).toFloat() + kb.panX + anim.offsetXFrac * outW
        val cy = (eff.posY * scaleToCanvas).toFloat() + kb.panY + anim.offsetYFrac * outH

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = (effectiveAlpha * 255).roundToInt()
            PixelEffects.applyBlendMode(this, c.blendMode)
        }
        val totalScale = eff.scale * kb.scale * anim.scale
        val m = Matrix().apply {
            postScale(bw / processed.width.coerceAtLeast(1), bh / processed.height.coerceAtLeast(1))
            postTranslate(-bw / 2f, -bh / 2f)
            postScale(
                (totalScale * if (c.mirrored) -1.0 else 1.0).toFloat(),
                (totalScale * if (c.flipped) -1.0 else 1.0).toFloat(),
            )
            postRotate(eff.rotation.toFloat() + anim.rotationDeg)
            postTranslate(cx, cy)
        }
        canvas.drawBitmap(processed, m, paint)
        if (ownsProcessed && processed !== raw) processed.recycle()
    }

    private fun cropBitmapIfNeeded(src: Bitmap, c: ClipRecord, recycleInput: Boolean): Bitmap {
        if (c.cropLeft <= 0.001 && c.cropTop <= 0.001 && c.cropRight >= 0.999 && c.cropBottom >= 0.999) {
            return src
        }
        val w = src.width
        val h = src.height
        val sx = (c.cropLeft * w).roundToInt().coerceIn(0, max(0, w - 1))
        val sy = (c.cropTop * h).roundToInt().coerceIn(0, max(0, h - 1))
        val ex = (c.cropRight * w).roundToInt().coerceIn(sx + 1, w)
        val ey = (c.cropBottom * h).roundToInt().coerceIn(sy + 1, h)
        val cropped = Bitmap.createBitmap(src, sx, sy, ex - sx, ey - sy)
        if (recycleInput && src !== cropped) src.recycle()
        return cropped
    }

    private fun drawFittedClipFrame(
        canvas: Canvas,
        c: ClipRecord,
        time: Long,
        outW: Int,
        outH: Int,
        draft: Boolean,
    ) {
        val sx = outW.toFloat() / snapshot.width.coerceAtLeast(1)
        drawClipTransformed(canvas, c, time, outW, outH, sx, draft)
    }

    private fun resolveVideoPath(item: MediaItemRecord, draft: Boolean): String {
        if (useProxy && draft && item.proxyPath.isNotEmpty() && File(item.proxyPath).isFile) {
            return item.proxyPath
        }
        return item.path
    }

    private fun loadClipSourceBitmap(
        c: ClipRecord,
        time: Long,
        maxSide: Int,
        draft: Boolean,
        sequential: Boolean = true,
    ): Bitmap? {
        val item = snapshot.items[c.itemId]
        return when (c.kind) {
            ClipKind.BLANK -> Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).also { Canvas(it).drawColor(Color.BLACK) }
            ClipKind.IMAGE -> {
                if (c.frameHold != null && item != null) {
                    RenderCaches.getVideoFrame(resolveVideoPath(item, draft), c.frameHold!!, maxSide, draft, sequential = false)
                } else if (item != null) {
                    RenderCaches.getStillBitmap(item.path, maxSide)
                } else null
            }
            ClipKind.VIDEO -> {
                if (item == null || item.path.isEmpty()) return null
                val rel = (time - c.start).coerceAtLeast(0L)
                val srcTime = c.sourceIn + SpeedCurveMath.sourceOffsetTicks(rel, c.duration, c.speed, c.speedCurve)
                RenderCaches.getVideoFrame(resolveVideoPath(item, draft), srcTime, maxSide, draft, sequential = sequential)
            }
            else -> null
        }
    }

    private fun drawTextClip(
        canvas: Canvas,
        c: ClipRecord,
        time: Long,
        outW: Int,
        outH: Int,
        scaleToCanvas: Float,
    ) {
        val text = c.text
        if (text.isBlank()) return
        val relTicks = (time - c.start).coerceAtLeast(0L)
        val eff = TimelineEdits.effectiveTransformAt(snapshot, c, relTicks)
        if (eff.opacity <= 0.001) return
        val anim = PresetsCatalog.computeClipAnimation(
            animIn = c.animIn,
            animInDuration = c.animInDuration,
            animOut = c.animOut,
            animOutDuration = c.animOutDuration,
            relTimeTicks = relTicks,
            clipDurationTicks = c.duration,
        )
        val effectiveAlpha = (eff.opacity.coerceIn(0.0, 1.0) * anim.alpha).coerceIn(0.0, 1.0)
        if (effectiveAlpha <= 0.001) return

        val st = c.textStyle ?: TextStyle("Inter", "SemiBold", snapshot.width * 0.13, 0xFFFFFFFFu, null, null, false, TextAlign.CENTER, 1.0)
        val sizePx = (st.size * scaleToCanvas).toFloat().coerceAtLeast(6f)
        val boxW = (outW * st.width.coerceIn(0.1, 1.0)).toFloat().coerceAtLeast(20f)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            typeface = TextMeasureHelper.resolveTypeface(st.font, st.fontStyle)
            color = st.color.toInt()
            if (st.shadow) setShadowLayer(sizePx * 0.12f, 0f, sizePx * 0.08f, Color.argb(175, 0, 0, 0))
        }
        val lines = TextMeasureHelper.wrapText(text, fillPaint, boxW)
        val fm = fillPaint.fontMetrics
        val lineH = (fm.descent - fm.ascent) * 1.15f
        val maxW = lines.maxOfOrNull { fillPaint.measureText(it) }?.coerceAtLeast(10f) ?: 10f
        val totalH = (lines.size * lineH).coerceAtLeast(sizePx)

        val cx = (eff.posX * scaleToCanvas).toFloat() + anim.offsetXFrac * outW
        val cy = (eff.posY * scaleToCanvas).toFloat() + anim.offsetYFrac * outH

        val layerSave = if (effectiveAlpha < 0.995) {
            canvas.saveLayerAlpha(0f, 0f, outW.toFloat(), outH.toFloat(), (effectiveAlpha * 255).roundToInt())
        } else {
            canvas.save()
        }
        canvas.translate(cx, cy)
        canvas.rotate(eff.rotation.toFloat() + anim.rotationDeg)
        val totalScale = eff.scale * anim.scale
        canvas.scale(
            (totalScale * if (c.mirrored) -1.0 else 1.0).toFloat(),
            (totalScale * if (c.flipped) -1.0 else 1.0).toFloat(),
        )

        val top = -totalH / 2f
        val padX = sizePx * 0.35f
        val padY = sizePx * 0.18f

        st.background?.let { bgCol ->
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgCol.toInt() }
            val r = RectF(-maxW / 2f - padX, top - padY, maxW / 2f + padX, top + totalH + padY)
            canvas.drawRoundRect(r, sizePx * 0.25f, sizePx * 0.25f, bgPaint)
        }

        val strokePaint = st.stroke?.let { sc ->
            Paint(fillPaint).apply {
                style = Paint.Style.STROKE
                strokeWidth = (sizePx * 0.10f).coerceAtLeast(2f)
                strokeJoin = Paint.Join.ROUND
                color = sc.toInt()
                clearShadowLayer()
            }
        }

        for ((idx, line) in lines.withIndex()) {
            val lw = fillPaint.measureText(line)
            val x = when (st.align) {
                TextAlign.LEFT -> -maxW / 2f
                TextAlign.CENTER -> -lw / 2f
                TextAlign.RIGHT -> maxW / 2f - lw
            }
            val baseline = top + idx * lineH - fm.ascent
            strokePaint?.let { canvas.drawText(line, x, baseline, it) }
            canvas.drawText(line, x, baseline, fillPaint)
        }
        canvas.restoreToCount(layerSave)
    }

    private data class TimedCaptionWord(
        val word: String,
        val startSec: Double,
        val endSec: Double,
    )

    private fun resolveCaptionWords(active: CaptionRecord, transcript: TranscriptData?): List<TimedCaptionWord> {
        val rawWords = active.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (rawWords.isEmpty()) return emptyList()
        val startSec = active.start.toDouble() / TPS.toDouble()
        val endSec = active.end.toDouble() / TPS.toDouble()
        val trWords = transcript?.allWords().orEmpty()
            .filter { w ->
                val mid = 0.5 * (w.startSec + w.endSec)
                mid >= startSec - 0.12 && mid <= endSec + 0.12
            }
        if (trWords.size == rawWords.size) {
            return rawWords.mapIndexed { idx, w ->
                TimedCaptionWord(w, trWords[idx].startSec, trWords[idx].endSec.coerceAtLeast(trWords[idx].startSec + 0.04))
            }
        }
        // Proportional fallback if user edited caption text or words don't align 1:1
        val span = (endSec - startSec).coerceAtLeast(0.08)
        val totalChars = rawWords.sumOf { it.length }.coerceAtLeast(1)
        val out = ArrayList<TimedCaptionWord>(rawWords.size)
        var cur = startSec
        for ((idx, w) in rawWords.withIndex()) {
            val next = if (idx == rawWords.lastIndex) startSec + span else cur + span * (w.length.toDouble() / totalChars.toDouble())
            out += TimedCaptionWord(w, cur, next.coerceAtLeast(cur + 0.04))
            cur = next
        }
        return out
    }

    private fun drawCaption(
        canvas: Canvas,
        active: CaptionRecord,
        transcript: TranscriptData?,
        look: CaptionLook,
        time: Long,
        outW: Int,
        outH: Int,
    ) {
        val text = active.text
        val sizePx = (min(outW, outH) * 0.055f * look.scale.toFloat()).coerceIn(10f, outH * 0.2f)
        val baseColor = look.textColor.toInt()
        val hiColor = look.highlightColor.toInt()
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            typeface = TextMeasureHelper.resolveTypeface("Inter", "Bold")
            color = baseColor
            if (!look.background) setShadowLayer(sizePx * 0.14f, 0f, sizePx * 0.06f, Color.argb(200, 0, 0, 0))
        }
        val maxW = outW * 0.84f
        val lines = TextMeasureHelper.wrapText(text, fill, maxW)
        val fm = fill.fontMetrics
        val lineH = (fm.descent - fm.ascent) * 1.18f
        val blockW = lines.maxOfOrNull { fill.measureText(it) } ?: 0f
        val blockH = lines.size * lineH

        val cy = when (look.position) {
            CaptionPosition.TOP -> outH * 0.16f + blockH / 2f
            CaptionPosition.MIDDLE -> outH * 0.50f
            CaptionPosition.BOTTOM -> outH * 0.82f - blockH / 2f
        }
        var top = cy - blockH / 2f

        if (look.style == CaptionAnimStyle.NONE) {
            if (look.background) {
                val padX = sizePx * 0.45f
                val padY = sizePx * 0.22f
                val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 12, 12, 14) }
                canvas.drawRoundRect(
                    RectF(outW / 2f - blockW / 2f - padX, top - padY, outW / 2f + blockW / 2f + padX, top + blockH + padY),
                    sizePx * 0.28f,
                    sizePx * 0.28f,
                    bg,
                )
            } else {
                val outline = Paint(fill).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = (sizePx * 0.12f).coerceAtLeast(2f)
                    strokeJoin = Paint.Join.ROUND
                    color = Color.BLACK
                }
                for ((i, line) in lines.withIndex()) {
                    val x = (outW - fill.measureText(line)) / 2f
                    val base = top + i * lineH - fm.ascent
                    canvas.drawText(line, x, base, outline)
                }
            }
            for ((i, line) in lines.withIndex()) {
                val x = (outW - fill.measureText(line)) / 2f
                val base = top + i * lineH - fm.ascent
                canvas.drawText(line, x, base, fill)
            }
            return
        }

        val timeSec = time.toDouble() / TPS.toDouble()
        val elapsedSec = ((time - active.start).coerceAtLeast(0L).toDouble() / TPS.toDouble()).toFloat()
        val timedWords = resolveCaptionWords(active, transcript)
        var activeWordIdx = timedWords.indexOfFirst { timeSec >= it.startSec && timeSec <= it.endSec }
        if (activeWordIdx < 0 && timedWords.isNotEmpty()) {
            activeWordIdx = timedWords.indexOfLast { timeSec >= it.startSec }.coerceAtLeast(0)
        }

        var fadeAlpha = 255
        if (look.style == CaptionAnimStyle.FADE_UP) {
            val k = (elapsedSec / 0.22f).coerceIn(0f, 1f)
            val ease = 1f - (1f - k) * (1f - k) * (1f - k)
            top += (1f - ease) * sizePx * 0.55f
            fadeAlpha = (ease * 255f).roundToInt().coerceIn(0, 255)
        }

        val savedLayer = if (fadeAlpha < 254) {
            canvas.saveLayerAlpha(0f, 0f, outW.toFloat(), outH.toFloat(), fadeAlpha)
        } else {
            canvas.save()
        }

        if (look.background) {
            val padX = sizePx * 0.45f
            val padY = sizePx * 0.22f
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 12, 12, 14) }
            canvas.drawRoundRect(
                RectF(outW / 2f - blockW / 2f - padX, top - padY, outW / 2f + blockW / 2f + padX, top + blockH + padY),
                sizePx * 0.28f,
                sizePx * 0.28f,
                bg,
            )
        }

        val outlineBase = Paint(fill).apply {
            style = Paint.Style.STROKE
            strokeWidth = (sizePx * 0.12f).coerceAtLeast(2f)
            strokeJoin = Paint.Join.ROUND
            color = Color.BLACK
            clearShadowLayer()
        }
        val spaceW = fill.measureText(" ")
        val boxLuminance = 0.299f * Color.red(hiColor) + 0.587f * Color.green(hiColor) + 0.114f * Color.blue(hiColor)
        val karaokeActiveTextColor = if (boxLuminance > 150f) Color.BLACK else Color.WHITE

        var wordCursor = 0
        for ((lineIdx, line) in lines.withIndex()) {
            val lineWords = line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val lineWidth = fill.measureText(line)
            var xCur = (outW - lineWidth) / 2f
            val baseY = top + lineIdx * lineH - fm.ascent

            for (wStr in lineWords) {
                val idx = wordCursor++
                val wWidth = fill.measureText(wStr)
                val tw = timedWords.getOrNull(idx)
                val isVisible = if (look.style == CaptionAnimStyle.TYPEWRITER) {
                    tw == null || timeSec >= tw.startSec - 0.02 || idx == 0
                } else {
                    true
                }
                val isActive = idx == activeWordIdx
                if (isVisible) {
                    val wordColor = when (look.style) {
                        CaptionAnimStyle.KARAOKE_BOX -> if (isActive) karaokeActiveTextColor else baseColor
                        CaptionAnimStyle.NONE -> baseColor
                        else -> if (isActive) hiColor else baseColor
                    }
                    val popScale = if (look.style == CaptionAnimStyle.WORD_POP && isActive && tw != null) {
                        val dur = (tw.endSec - tw.startSec).coerceAtLeast(0.08)
                        val p = ((timeSec - tw.startSec) / min(0.16, dur * 0.6)).toFloat().coerceIn(0f, 1f)
                        1f + 0.18f * (1f - (1f - p) * (1f - p))
                    } else {
                        1f
                    }

                    if (look.style == CaptionAnimStyle.KARAOKE_BOX && isActive) {
                        val pxPad = sizePx * 0.18f
                        val pyPad = sizePx * 0.08f
                        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = hiColor }
                        canvas.drawRoundRect(
                            RectF(
                                xCur - pxPad,
                                baseY + fm.ascent - pyPad,
                                xCur + wWidth + pxPad,
                                baseY + fm.descent + pyPad,
                            ),
                            sizePx * 0.22f,
                            sizePx * 0.22f,
                            pillPaint,
                        )
                    }

                    canvas.save()
                    if (popScale != 1f) {
                        val midX = xCur + wWidth / 2f
                        val midY = baseY + (fm.ascent + fm.descent) / 2f
                        canvas.scale(popScale, popScale, midX, midY)
                    }
                    if (!look.background && !(look.style == CaptionAnimStyle.KARAOKE_BOX && isActive)) {
                        canvas.drawText(wStr, xCur, baseY, outlineBase)
                    }
                    fill.color = wordColor
                    canvas.drawText(wStr, xCur, baseY, fill)
                    canvas.restore()
                }
                xCur += wWidth + spaceW
            }
        }
        canvas.restoreToCount(savedLayer)
    }

    private fun scaledDimensions(w: Int, h: Int, maxSide: Int): Pair<Int, Int> {
        val sw = w.coerceAtLeast(2)
        val sh = h.coerceAtLeast(2)
        val m = maxSide.coerceIn(16, 4096)
        val k = min(1.0, m.toDouble() / max(sw, sh).toDouble())
        val ew = ((sw * k / 2.0).roundToInt() * 2).coerceAtLeast(2)
        val eh = ((sh * k / 2.0).roundToInt() * 2).coerceAtLeast(2)
        return ew to eh
    }
}
