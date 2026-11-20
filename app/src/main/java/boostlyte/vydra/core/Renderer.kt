package boostlyte.vydra.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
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

        // 1. Main track (lane 0) + transitions
        val main = snapshot.videoLanes.firstOrNull()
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
                    renderOverlayClip(canvas, c, time, outW, outH, sx, draft)
                }
            }
        }

        // 3. Burn-in captions
        snapshot.captionTrack?.let { ct ->
            val active = ct.captions.firstOrNull { time >= it.start && time < it.end }
            if (active != null && active.text.isNotBlank()) {
                drawCaption(canvas, active.text, ct.look, outW, outH)
            }
        }

        return outBmp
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

            val spd = abs(c.speed).coerceIn(0.1, 10.0)
            val vol = c.volume.toFloat().coerceIn(0f, 2f)
            val clipStartSample = c.start / ticksPerSample
            val clipEndSample = c.end / ticksPerSample

            val firstIdx = max(0L, clipStartSample - start).toInt()
            val lastIdx = min(count.toLong(), clipEndSample - start).toInt()
            for (i in firstIdx until lastIdx) {
                val sampleTick = (start + i) * ticksPerSample
                val relTick = sampleTick - c.start
                var gain = vol
                if (c.fadeIn > 0L && relTick < c.fadeIn) {
                    gain *= (relTick.toFloat() / c.fadeIn.toFloat()).coerceIn(0f, 1f)
                }
                val remTick = c.end - sampleTick
                if (c.fadeOut > 0L && remTick < c.fadeOut) {
                    gain *= (remTick.toFloat() / c.fadeOut.toFloat()).coerceIn(0f, 1f)
                }
                val srcTick = c.sourceIn + (relTick * spd).roundToLong()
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
        val (tw, th) = scaledDimensions(raw.width, raw.height, side)
        var work = Bitmap.createScaledBitmap(raw, tw, th, true)
        if (filter.isNotEmpty()) {
            work = PixelEffects.applyFilter(work, filter, filterAmount, recycleInput = true)
        }
        if (effect.isNotEmpty()) {
            val sec = ((time - loc.start).coerceAtLeast(0L).toDouble() / TPS)
            work = PixelEffects.applyEffect(work, effect, effectAmount, sec, recycleInput = true)
        }
        return FrameUtils.bitmapToFrame(work, time, recycle = true)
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
            val bmpA = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val ca = Canvas(bmpA).apply { drawColor(Color.BLACK) }
            activeTr.from?.let { id ->
                main.clips.firstOrNull { it.id == id }?.let { c ->
                    drawClipTransformed(ca, c, time, outW, outH, scaleToCanvas, draft)
                }
            }
            val bmpB = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val cb = Canvas(bmpB).apply { drawColor(Color.BLACK) }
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

    private fun renderOverlayClip(
        canvas: Canvas,
        c: ClipRecord,
        time: Long,
        outW: Int,
        outH: Int,
        scaleToCanvas: Float,
        draft: Boolean,
    ) {
        if (c.kind == ClipKind.TEXT) {
            drawTextClip(canvas, c, outW, outH, scaleToCanvas)
            return
        }
        drawClipTransformed(canvas, c, time, outW, outH, scaleToCanvas, draft)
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
        if (c.opacity <= 0.001) return
        val progress = ((time - c.start).toDouble() / c.duration.coerceAtLeast(1L).toDouble())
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
                userScale = c.scale.toFloat(),
            )
        } else {
            KenBurnsTransform(1f, 0f, 0f)
        }
        val maxTarget = (max(outW, outH) * (c.scale * kb.scale).coerceIn(0.25, 2.5)).roundToInt().coerceIn(64, 2160)
        val raw = loadClipSourceBitmap(c, time, maxTarget, draft) ?: return
        var processed = raw
        var ownsProcessed = false

        if (c.filter.isNotEmpty()) {
            val filtered = PixelEffects.applyFilter(processed, c.filter, c.filterAmount, recycleInput = ownsProcessed)
            if (filtered !== processed) ownsProcessed = true
            processed = filtered
        }
        if (c.effect.isNotEmpty()) {
            val sec = (time - c.start).coerceAtLeast(0L).toDouble() / TPS
            val effected = PixelEffects.applyEffect(processed, c.effect, c.effectAmount, sec, recycleInput = ownsProcessed)
            if (effected !== processed) ownsProcessed = true
            processed = effected
        }

        val cx = ((c.posX ?: (snapshot.width / 2.0)) * scaleToCanvas).toFloat() + kb.panX
        val cy = ((c.posY ?: (snapshot.height / 2.0)) * scaleToCanvas).toFloat() + kb.panY

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = (c.opacity.coerceIn(0.0, 1.0) * 255).roundToInt()
        }
        val m = Matrix().apply {
            postScale(bw / processed.width.coerceAtLeast(1), bh / processed.height.coerceAtLeast(1))
            postTranslate(-bw / 2f, -bh / 2f)
            postScale(
                (c.scale * kb.scale * if (c.mirrored) -1.0 else 1.0).toFloat(),
                (c.scale * kb.scale * if (c.flipped) -1.0 else 1.0).toFloat(),
            )
            postRotate(c.rotation.toFloat())
            postTranslate(cx, cy)
        }
        canvas.drawBitmap(processed, m, paint)
        if (ownsProcessed && processed !== raw) processed.recycle()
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
                val srcTime = c.sourceIn + (rel * abs(c.speed)).roundToLong()
                RenderCaches.getVideoFrame(resolveVideoPath(item, draft), srcTime, maxSide, draft, sequential = sequential)
            }
            else -> null
        }
    }

    private fun drawTextClip(
        canvas: Canvas,
        c: ClipRecord,
        outW: Int,
        outH: Int,
        scaleToCanvas: Float,
    ) {
        val text = c.text
        if (text.isBlank()) return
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

        val cx = ((c.posX ?: (snapshot.width / 2.0)) * scaleToCanvas).toFloat()
        val cy = ((c.posY ?: (snapshot.height / 2.0)) * scaleToCanvas).toFloat()

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(c.rotation.toFloat())
        canvas.scale(
            (c.scale * if (c.mirrored) -1.0 else 1.0).toFloat(),
            (c.scale * if (c.flipped) -1.0 else 1.0).toFloat(),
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
        canvas.restore()
    }

    private fun drawCaption(canvas: Canvas, text: String, look: CaptionLook, outW: Int, outH: Int) {
        val sizePx = (min(outW, outH) * 0.055f * look.scale.toFloat()).coerceIn(10f, outH * 0.2f)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            typeface = TextMeasureHelper.resolveTypeface("Inter", "Bold")
            color = Color.WHITE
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
        val top = cy - blockH / 2f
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
