package boostlyte.vydra.core

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object FrameUtils {
    fun bitmapToFrame(bitmap: Bitmap, time: Long, recycle: Boolean = false): Frame {
        val w = bitmap.width
        val h = bitmap.height
        val rgba = ByteArray(w * h * 4)
        bitmap.copyPixelsToBuffer(ByteBuffer.wrap(rgba))
        if (recycle) bitmap.recycle()
        return Frame(w.toUInt(), h.toUInt(), time, rgba)
    }
}

object PixelEffects {
    fun applyFilter(src: Bitmap, filterId: String, amount: Double, recycleInput: Boolean = false): Bitmap {
        val look = PresetsCatalog.findLook(filterId) ?: return src
        val k = (if (amount.isFinite()) amount.coerceIn(0.0, 200.0) else 100.0) / 100.0
        if (k <= 0.001) return src

        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        // Color matrix pass: exposure, contrast, saturation, temperature, tint, fade
        val cm = ColorMatrix()
        val sat = (1.0 + (look.saturation / 100.0) * k).toFloat().coerceIn(0f, 2.5f)
        cm.setSaturation(sat)

        val exp = Math.pow(2.0, look.exposure * k).toFloat()
        val cFactor = (1.0 + (look.contrast / 100.0) * k).toFloat().coerceIn(0.2f, 2.5f)
        val scale = exp * cFactor
        val temp = (look.temperature / 100.0 * k).toFloat() * 32f
        val tint = (look.tint / 100.0 * k).toFloat() * 24f
        val fadeOffset = (look.fade / 100.0 * k).toFloat() * 38f
        val blacksOffset = (look.blacks / 100.0 * k).toFloat() * 20f
        val transBase = 128f * (1f - cFactor) + fadeOffset + blacksOffset

        val rTint = (look.highlightTint[0] + look.shadowTint[0]) * 0.5f * k.toFloat() * 65f
        val gTint = (look.highlightTint[1] + look.shadowTint[1]) * 0.5f * k.toFloat() * 65f
        val bTint = (look.highlightTint[2] + look.shadowTint[2]) * 0.5f * k.toFloat() * 65f

        val tone = ColorMatrix(
            floatArrayOf(
                scale, 0f, 0f, 0f, transBase + temp + rTint,
                0f, scale, 0f, 0f, transBase - tint + gTint,
                0f, 0f, scale, 0f, transBase - temp + bTint,
                0f, 0f, 0f, 1f, 0f,
            )
        )
        cm.postConcat(tone)

        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        paint.colorFilter = ColorMatrixColorFilter(cm)
        canvas.drawBitmap(src, 0f, 0f, paint)

        // Vignette overlay
        if (look.vignette * k < -0.05) {
            val strength = ((-look.vignette * k) / 2.2).coerceIn(0.0, 0.85).toFloat()
            val radius = maxOf(w, h) * 0.72f
            val vp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    w / 2f, h / 2f, radius,
                    intArrayOf(0x00000000, ((strength * 255).toInt().coerceIn(0, 220) shl 24)),
                    floatArrayOf(0.45f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), vp)
        }

        // Film grain pass (fast hash noise)
        if (look.grain * k > 1.0) {
            addGrain(out, (look.grain * k).toFloat(), monochrome = true)
        }

        if (recycleInput && src !== out) src.recycle()
        return out
    }

    fun applyAdjust(src: Bitmap, adj: AdjustSettings, recycleInput: Boolean = false): Bitmap {
        if (adj.isIdentity) return src
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val cm = ColorMatrix()
        val sat = (1.0 + adj.saturation.coerceIn(-100.0, 100.0) / 100.0).toFloat().coerceIn(0f, 2.5f)
        cm.setSaturation(sat)

        val bright = (adj.brightness.coerceIn(-100.0, 100.0) / 100.0 * 75.0).toFloat()
        val cFactor = (1.0 + adj.contrast.coerceIn(-100.0, 100.0) / 100.0 * 0.85).toFloat().coerceIn(0.15f, 2.3f)
        val temp = (adj.temperature.coerceIn(-100.0, 100.0) / 100.0 * 32.0).toFloat()
        val tint = (adj.tint.coerceIn(-100.0, 100.0) / 100.0 * 24.0).toFloat()
        val fadeOffset = (adj.fade.coerceIn(0.0, 100.0) / 100.0 * 44.0).toFloat()
        val transBase = 128f * (1f - cFactor) + bright + fadeOffset

        val tone = ColorMatrix(
            floatArrayOf(
                cFactor, 0f, 0f, 0f, transBase + temp,
                0f, cFactor, 0f, 0f, transBase - tint,
                0f, 0f, cFactor, 0f, transBase - temp,
                0f, 0f, 0f, 1f, 0f,
            )
        )
        cm.postConcat(tone)

        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        }
        canvas.drawBitmap(src, 0f, 0f, paint)

        // Highlights / shadows pass via quantized luminance LUT
        if (abs(adj.highlights) >= 0.5 || abs(adj.shadows) >= 0.5) {
            val shAmt = (adj.shadows.coerceIn(-100.0, 100.0) / 100.0).toFloat() * 80f
            val hiAmt = (adj.highlights.coerceIn(-100.0, 100.0) / 100.0).toFloat() * 80f
            val deltaLut = IntArray(256) { luma ->
                val u = luma / 255f
                val sw = (1f - u) * (1f - u)
                val hw = u * u
                (shAmt * sw + hiAmt * hw).roundToInt()
            }
            val pixels = IntArray(w * h)
            out.getPixels(pixels, 0, w, 0, 0, w, h)
            for (i in pixels.indices) {
                val px = pixels[i]
                val a = px and 0xFF000000.toInt()
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val luma = ((r * 77 + g * 150 + b * 29) ushr 8).coerceIn(0, 255)
                val d = deltaLut[luma]
                if (d != 0) {
                    val nr = (r + d).coerceIn(0, 255)
                    val ng = (g + d).coerceIn(0, 255)
                    val nb = (b + d).coerceIn(0, 255)
                    pixels[i] = a or (nr shl 16) or (ng shl 8) or nb
                }
            }
            out.setPixels(pixels, 0, w, 0, 0, w, h)
        }

        // Unsharp / cross sharpen
        if (adj.sharpen > 1.0 && w > 2 && h > 2) {
            val k = (adj.sharpen.coerceIn(0.0, 100.0) / 100.0 * 0.42).toFloat()
            val srcPx = IntArray(w * h)
            val dstPx = IntArray(w * h)
            out.getPixels(srcPx, 0, w, 0, 0, w, h)
            srcPx.copyInto(dstPx)
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    val c = srcPx[idx]
                    val u = srcPx[idx - w]
                    val d = srcPx[idx + w]
                    val l = srcPx[idx - 1]
                    val r = srcPx[idx + 1]
                    val cr = (c ushr 16) and 0xFF
                    val cg = (c ushr 8) and 0xFF
                    val cb = c and 0xFF
                    val lr = ((u ushr 16) and 0xFF) + ((d ushr 16) and 0xFF) + ((l ushr 16) and 0xFF) + ((r ushr 16) and 0xFF)
                    val lg = ((u ushr 8) and 0xFF) + ((d ushr 8) and 0xFF) + ((l ushr 8) and 0xFF) + ((r ushr 8) and 0xFF)
                    val lb = (u and 0xFF) + (d and 0xFF) + (l and 0xFF) + (r and 0xFF)
                    val nr = (cr + k * (4 * cr - lr)).roundToInt().coerceIn(0, 255)
                    val ng = (cg + k * (4 * cg - lg)).roundToInt().coerceIn(0, 255)
                    val nb = (cb + k * (4 * cb - lb)).roundToInt().coerceIn(0, 255)
                    dstPx[idx] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
                }
            }
            out.setPixels(dstPx, 0, w, 0, 0, w, h)
        }

        // Vignette overlay
        if (adj.vignette > 0.5) {
            val strength = (adj.vignette.coerceIn(0.0, 100.0) / 100.0 * 0.85).toFloat()
            val radius = maxOf(w, h) * 0.72f
            val vp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    w / 2f, h / 2f, radius,
                    intArrayOf(0x00000000, ((strength * 255).toInt().coerceIn(0, 225) shl 24)),
                    floatArrayOf(0.42f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), vp)
        }

        // Grain
        if (adj.grain > 1.0) {
            addGrain(out, (adj.grain.coerceIn(0.0, 100.0) * 0.42).toFloat(), monochrome = true)
        }

        if (recycleInput && src !== out) src.recycle()
        return out
    }

    fun blurBitmap(src: Bitmap, radiusFactor: Float, outW: Int, outH: Int, recycleInput: Boolean = false): Bitmap {
        val factor = radiusFactor.coerceIn(0.05f, 1f)
        val downScale = 3f + factor * 14f
        val sw = maxOf(4, (outW / downScale).roundToInt())
        val sh = maxOf(4, (outH / downScale).roundToInt())
        val down = Bitmap.createScaledBitmap(src, sw, sh, true)
        val mid = Bitmap.createScaledBitmap(down, maxOf(8, sw * 2), maxOf(8, sh * 2), true)
        down.recycle()
        val up = Bitmap.createScaledBitmap(mid, outW.coerceAtLeast(2), outH.coerceAtLeast(2), true)
        mid.recycle()
        if (recycleInput && src !== up) src.recycle()
        return up
    }

    fun applyChromaKey(src: Bitmap, ck: ChromaKeySettings, recycleInput: Boolean = false): Bitmap {
        if (!ck.enabled) return src
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val keyArg = ck.keyColor.toInt()
        val kr = (keyArg ushr 16) and 0xFF
        val kg = (keyArg ushr 8) and 0xFF
        val kb = keyArg and 0xFF

        val keyY = 0.299f * kr + 0.587f * kg + 0.114f * kb
        val keyCb = -0.168736f * kr - 0.331264f * kg + 0.5f * kb
        val keyCr = 0.5f * kr - 0.418688f * kg - 0.081312f * kb
        val keyChromaMag = sqrt(keyCb * keyCb + keyCr * keyCr)
        val isAchromatic = keyChromaMag < 20f

        val sim = (ck.similarity.coerceIn(0.01, 1.0) * (if (isAchromatic) 190.0 else 155.0)).toFloat()
        val smooth = (ck.smoothness.coerceIn(0.0, 1.0) * 110.0 + 4.0).toFloat()
        val spillAmt = ck.spill.coerceIn(0.0, 1.0).toFloat()
        val greenKey = !isAchromatic && kg >= kr && kg >= kb
        val blueKey = !isAchromatic && kb > kr && kb > kg

        for (i in pixels.indices) {
            val px = pixels[i]
            val a = (px ushr 24) and 0xFF
            if (a == 0) continue
            var r = (px ushr 16) and 0xFF
            var g = (px ushr 8) and 0xFF
            var b = px and 0xFF

            val dist = if (isAchromatic) {
                val dr = (r - kr).toFloat()
                val dg = (g - kg).toFloat()
                val db = (b - kb).toFloat()
                sqrt(dr * dr + dg * dg + db * db) * 0.65f
            } else {
                val py = 0.299f * r + 0.587f * g + 0.114f * b
                val pcb = -0.168736f * r - 0.331264f * g + 0.5f * b
                val pcr = 0.5f * r - 0.418688f * g - 0.081312f * b
                val dCb = pcb - keyCb
                val dCr = pcr - keyCr
                val dY = (py - keyY) * 0.22f
                sqrt(dCb * dCb + dCr * dCr + dY * dY)
            }

            val maskFactor = when {
                dist <= sim -> 0f
                dist >= sim + smooth -> 1f
                else -> {
                    val t = ((dist - sim) / smooth).coerceIn(0f, 1f)
                    t * t * (3f - 2f * t)
                }
            }

            val newA = (a * maskFactor).roundToInt().coerceIn(0, 255)
            if (newA == 0) {
                pixels[i] = 0
                continue
            }

            if (spillAmt > 0.01f) {
                if (greenKey) {
                    val rbMax = maxOf(r, b)
                    if (g > rbMax) {
                        val excess = ((g - rbMax) * spillAmt).roundToInt()
                        g = (g - excess).coerceIn(0, 255)
                    }
                } else if (blueKey) {
                    val rgMax = maxOf(r, g)
                    if (b > rgMax) {
                        val excess = ((b - rgMax) * spillAmt).roundToInt()
                        b = (b - excess).coerceIn(0, 255)
                    }
                }
            }
            pixels[i] = (newA shl 24) or (r shl 16) or (g shl 8) or b
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        if (recycleInput && src !== out) src.recycle()
        return out
    }

    fun applyMask(src: Bitmap, mask: MaskSettings, recycleInput: Boolean = false): Bitmap {
        if (mask.shape == MaskShape.NONE) return src
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val outCanvas = Canvas(out)
        outCanvas.drawBitmap(src, 0f, 0f, null)

        val maskBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val mc = Canvas(maskBmp)
        if (mask.invert) mc.drawColor(Color.WHITE)

        val cx = (mask.centerX.coerceIn(0.0, 1.0) * w).toFloat()
        val cy = (mask.centerY.coerceIn(0.0, 1.0) * h).toFloat()
        val minDim = min(w, h).toFloat().coerceAtLeast(1f)
        val rx = (mask.scaleX.coerceIn(0.04, 2.0) * w * 0.5).toFloat().coerceAtLeast(2f)
        val ry = (mask.scaleY.coerceIn(0.04, 2.0) * h * 0.5).toFloat().coerceAtLeast(2f)
        val rot = mask.rotation.toFloat()
        val featherPx = (mask.feather.coerceIn(0.0, 1.0) * minDim * 0.22).toFloat()

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (mask.invert) Color.BLACK else Color.WHITE
            if (mask.invert) xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }

        mc.save()
        mc.translate(cx, cy)
        mc.rotate(rot)

        when (mask.shape) {
            MaskShape.NONE -> Unit
            MaskShape.LINEAR -> {
                val halfSpan = maxOf(2f, featherPx * 1.6f)
                val c0 = if (mask.invert) Color.TRANSPARENT else Color.WHITE
                val c1 = if (mask.invert) Color.WHITE else Color.TRANSPARENT
                val gp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(0f, -halfSpan, 0f, halfSpan, c0, c1, Shader.TileMode.CLAMP)
                }
                val reach = (w + h).toFloat()
                if (mask.invert) maskBmp.eraseColor(Color.TRANSPARENT)
                mc.drawRect(-reach, -reach, reach, reach, gp)
            }
            MaskShape.MIRROR -> {
                val halfBand = (mask.scaleY.coerceIn(0.04, 1.5) * h * 0.5).toFloat().coerceAtLeast(4f)
                val f = maxOf(2f, featherPx * 1.4f)
                val reach = (w + h).toFloat()
                val edge = halfBand + f
                val innerStop = (halfBand / edge).coerceIn(0f, 0.99f)
                val cCenter = if (mask.invert) Color.TRANSPARENT else Color.WHITE
                val cEdge = if (mask.invert) Color.WHITE else Color.TRANSPARENT
                if (mask.invert) maskBmp.eraseColor(Color.TRANSPARENT)
                val gp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(
                        0f, -edge, 0f, edge,
                        intArrayOf(cEdge, cCenter, cCenter, cEdge),
                        floatArrayOf(0f, 0.5f - innerStop * 0.5f, 0.5f + innerStop * 0.5f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                }
                mc.drawRect(-reach, -reach, reach, reach, gp)
            }
            MaskShape.CIRCLE -> {
                if (!mask.invert && featherPx > 1f) {
                    paint.maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL)
                }
                mc.drawOval(RectF(-rx, -ry, rx, ry), paint)
            }
            MaskShape.RECTANGLE -> {
                if (!mask.invert && featherPx > 1f) {
                    paint.maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL)
                }
                val cr = (mask.cornerRadius.coerceIn(0.0, 1.0) * min(rx, ry)).toFloat()
                mc.drawRoundRect(RectF(-rx, -ry, rx, ry), cr, cr, paint)
            }
            MaskShape.STAR -> {
                if (!mask.invert && featherPx > 1f) {
                    paint.maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL)
                }
                val path = buildStarPath(rx, ry)
                mc.drawPath(path, paint)
            }
            MaskShape.HEART -> {
                if (!mask.invert && featherPx > 1f) {
                    paint.maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL)
                }
                val path = buildHeartPath(rx, ry)
                mc.drawPath(path, paint)
            }
        }
        mc.restore()

        val dstIn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        outCanvas.drawBitmap(maskBmp, 0f, 0f, dstIn)
        maskBmp.recycle()

        if (recycleInput && src !== out) src.recycle()
        return out
    }

    fun applyBlendMode(paint: Paint, mode: BlendModeKind) {
        when (mode) {
            BlendModeKind.NORMAL -> paint.xfermode = null
            BlendModeKind.MULTIPLY -> paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
            BlendModeKind.SCREEN -> paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
            BlendModeKind.OVERLAY -> paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
            BlendModeKind.DARKEN -> paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DARKEN)
            BlendModeKind.LIGHTEN -> paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.LIGHTEN)
            BlendModeKind.ADD -> paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
            BlendModeKind.SOFT_LIGHT -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    paint.blendMode = BlendMode.SOFT_LIGHT
                } else {
                    paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
                }
            }
        }
    }

    private fun buildStarPath(rx: Float, ry: Float): Path {
        val path = Path()
        val outerR = 1.0f
        val innerR = 0.42f
        val pts = 10
        for (i in 0 until pts) {
            val angle = -PI / 2.0 + i * (PI / 5.0)
            val rad = if (i % 2 == 0) outerR else innerR
            val x = (cos(angle) * rad * rx).toFloat()
            val y = (sin(angle) * rad * ry).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        return path
    }

    private fun buildHeartPath(rx: Float, ry: Float): Path {
        val path = Path()
        path.moveTo(0f, ry * 0.85f)
        path.cubicTo(-rx * 1.15f, ry * 0.15f, -rx * 0.95f, -ry * 0.95f, 0f, -ry * 0.35f)
        path.cubicTo(rx * 0.95f, -ry * 0.95f, rx * 1.15f, ry * 0.15f, 0f, ry * 0.85f)
        path.close()
        return path
    }

    fun applyEffect(
        src: Bitmap,
        effectId: String,
        amount: Double,
        clipSeconds: Double,
        recycleInput: Boolean = false,
    ): Bitmap {
        if (effectId.isEmpty() || PresetsCatalog.findEffect(effectId) == null) return src
        val k = ((if (amount.isFinite()) amount else 50.0).coerceIn(0.0, 100.0) / 100.0).toFloat()
        if (k <= 0.001f) return src
        val w = src.width
        val h = src.height
        val t = clipSeconds.toFloat()

        val out: Bitmap = when (effectId) {
            "grow" -> {
                val s = 1f + 0.6f * k * ((t / 2f).coerceIn(0f, 1f))
                transformBitmap(src, scale = s)
            }
            "shrink" -> {
                val s = 1f + 0.6f * k * (1f - (t / 2f).coerceIn(0f, 1f))
                transformBitmap(src, scale = s)
            }
            "pulse" -> {
                val s = 1f + 0.25f * k * (0.5f + 0.5f * sin(t * 2f * PI.toFloat() * 2f))
                transformBitmap(src, scale = s)
            }
            "easy_shake", "impact_shake", "pulse_shake" -> {
                val freq = when (effectId) {
                    "impact_shake" -> 12f
                    "pulse_shake" -> 6f
                    else -> 2f
                }
                val dx = sin(t * freq * 6.28f) * w * 0.03f * k
                val dy = cos(t * freq * 4.71f) * h * 0.03f * k
                val rot = sin(t * freq * 3.14f) * (if (effectId == "impact_shake") 4f else 1.5f) * k
                val zoom = 1f + 0.08f * k
                transformBitmap(src, scale = zoom, rotDeg = rot, dx = dx, dy = dy)
            }
            "digital" -> {
                val block = (maxOf(4, (min(w, h) / 18f * k).roundToInt())).coerceAtLeast(2)
                val pix = pixelate(src, block)
                rgbSplit(pix, (w * 0.03f * k).roundToInt(), horizontal = true).also { pix.recycle() }
            }
            "glitchy" -> {
                glitchBitmap(src, k, t)
            }
            "rgb_drift" -> rgbSplit(src, (w * 0.05f * k).roundToInt(), horizontal = true)
            "rgb_pulse" -> {
                val amt = (w * 0.06f * k * (0.5f + 0.5f * sin(t * 9f))).roundToInt()
                rgbSplit(src, amt, horizontal = true)
            }
            "rgb_flicker" -> {
                val s = rgbSplit(src, (h * 0.04f * k).roundToInt(), horizontal = false)
                if ((t * 4f).toInt() % 2 == 0) {
                    val c = Canvas(s)
                    c.drawColor(Color.argb((80 * k).toInt().coerceIn(0, 180), 255, 255, 255))
                }
                s
            }
            "soft_leak", "warm_flare" -> {
                val res = src.copy(Bitmap.Config.ARGB_8888, true)
                val c = Canvas(res)
                val cx = if (effectId == "soft_leak") w * 0.15f else w * 0.85f
                val cy = h * 0.2f
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = RadialGradient(
                        cx, cy, maxOf(w, h) * 0.9f,
                        intArrayOf(
                            Color.argb((190 * k).toInt().coerceIn(0, 230), 255, if (effectId == "soft_leak") 140 else 190, 60),
                            Color.argb((90 * k).toInt().coerceIn(0, 140), 255, 80, 110),
                            0,
                        ),
                        floatArrayOf(0f, 0.45f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                }
                c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
                res
            }
            "dreamy", "tube_glow" -> {
                val blurred = fastBoxBlur(src, maxOf(2, (min(w, h) * 0.04f * k).roundToInt()))
                val res = src.copy(Bitmap.Config.ARGB_8888, true)
                val c = Canvas(res)
                val p = Paint().apply {
                    alpha = (170 * k).toInt().coerceIn(0, 220)
                    xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                }
                c.drawBitmap(blurred, 0f, 0f, p)
                blurred.recycle()
                if (effectId == "tube_glow") {
                    val split = rgbSplit(res, (w * 0.02f * k).roundToInt(), true)
                    res.recycle()
                    split
                } else res
            }
            "retro_screen" -> {
                val res = src.copy(Bitmap.Config.ARGB_8888, true)
                addGrain(res, 25f * k, monochrome = false)
                val c = Canvas(res)
                val linePaint = Paint().apply { color = Color.argb((55 * k).toInt(), 0, 0, 0) }
                var y = 0
                while (y < h) {
                    c.drawLine(0f, y.toFloat(), w.toFloat(), y.toFloat(), linePaint)
                    y += 3
                }
                res
            }
            "security" -> {
                val res = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(res)
                val cm = ColorMatrix().apply { setSaturation(0f) }
                c.drawBitmap(src, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(cm) })
                addGrain(res, 35f * k, monochrome = true)
                res
            }
            "gold_bokeh", "bokeh", "bokeh_blur", "gaussian" -> {
                val radius = maxOf(2, (min(w, h) * 0.05f * k).roundToInt())
                val b = fastBoxBlur(src, radius)
                if (effectId == "gold_bokeh") {
                    val c = Canvas(b)
                    c.drawColor(Color.argb((65 * k).toInt(), 255, 200, 90))
                }
                b
            }
            "chroma_blur" -> rgbSplit(src, maxOf(2, (w * 0.045f * k).roundToInt()), horizontal = true)
            "eye_focus" -> {
                val blurred = fastBoxBlur(src, maxOf(2, (min(w, h) * 0.045f * k).roundToInt()))
                val res = blurred.copy(Bitmap.Config.ARGB_8888, true)
                val c = Canvas(res)
                val path = Path().apply { addCircle(w / 2f, h / 2f, min(w, h) * 0.34f, Path.Direction.CW) }
                c.save()
                c.clipPath(path)
                c.drawBitmap(src, 0f, 0f, null)
                c.restore()
                blurred.recycle()
                res
            }
            else -> src.copy(Bitmap.Config.ARGB_8888, false)
        }
        if (recycleInput && src !== out) src.recycle()
        return out
    }

    fun applyTransition(a: Bitmap, b: Bitmap, preset: String, progress: Float): Bitmap {
        val k = progress.coerceIn(0f, 1f)
        val w = a.width
        val h = a.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        when (preset) {
            "dissolve", "soft_wipe", "blur_dissolve" -> {
                c.drawBitmap(a, 0f, 0f, p)
                p.alpha = (k * 255).roundToInt()
                c.drawBitmap(b, 0f, 0f, p)
            }
            "push_left" -> {
                c.drawBitmap(a, -w * k, 0f, p)
                c.drawBitmap(b, w * (1f - k), 0f, p)
            }
            "push_right" -> {
                c.drawBitmap(a, w * k, 0f, p)
                c.drawBitmap(b, -w * (1f - k), 0f, p)
            }
            "push_up" -> {
                c.drawBitmap(a, 0f, -h * k, p)
                c.drawBitmap(b, 0f, h * (1f - k), p)
            }
            "push_down" -> {
                c.drawBitmap(a, 0f, h * k, p)
                c.drawBitmap(b, 0f, -h * (1f - k), p)
            }
            "zoom_in", "cross_zoom", "chroma_zoom" -> {
                val sa = 1f + k * 0.8f
                val sb = 0.6f + 0.4f * k
                drawScaled(c, a, sa, 1f - k)
                drawScaled(c, b, sb, k)
            }
            "zoom_out" -> {
                drawScaled(c, a, 1f - 0.35f * k, 1f - k)
                drawScaled(c, b, 1.4f - 0.4f * k, k)
            }
            "twist_left", "twist_right", "spin_left", "spin_right" -> {
                val dir = if (preset.endsWith("left")) -1f else 1f
                val deg = if (preset.startsWith("spin")) 360f else 90f
                val first = k < 0.5f
                val bmp = if (first) a else b
                val angle = dir * deg * (if (first) k else k - 1f)
                val sc = if (first) 1f + k * 0.5f else 1.5f - (k - 0.5f) * 1.0f
                c.save()
                c.translate(w / 2f, h / 2f)
                c.rotate(angle)
                c.scale(sc, sc)
                c.drawBitmap(bmp, -w / 2f, -h / 2f, p)
                c.restore()
            }
            "flash_white", "flash_color", "flash_blur", "fade", "color_fade", "light_leak", "film_leak", "pink_light", "green_light", "chroma_burn" -> {
                val bmp = if (k < 0.5f) a else b
                c.drawBitmap(bmp, 0f, 0f, p)
                val flashAlpha = ((1f - abs(k - 0.5f) * 2f) * 240).roundToInt().coerceIn(0, 255)
                val col = when (preset) {
                    "fade" -> Color.BLACK
                    "flash_color", "pink_light" -> Color.rgb(255, 95, 165)
                    "green_light" -> Color.rgb(115, 255, 140)
                    "color_fade" -> Color.rgb(75, 45, 160)
                    "light_leak", "film_leak", "chroma_burn" -> Color.rgb(255, 165, 70)
                    else -> Color.WHITE
                }
                c.drawColor(Color.argb(flashAlpha, Color.red(col), Color.green(col), Color.blue(col)))
            }
            "wipe_left" -> wipeRect(c, a, b, RectF(w * (1f - k), 0f, w.toFloat(), h.toFloat()))
            "wipe_right" -> wipeRect(c, a, b, RectF(0f, 0f, w * k, h.toFloat()))
            "wipe_up" -> wipeRect(c, a, b, RectF(0f, h * (1f - k), w.toFloat(), h.toFloat()))
            "wipe_down" -> wipeRect(c, a, b, RectF(0f, 0f, w.toFloat(), h * k))
            "stroke_wipe" -> {
                wipeRect(c, a, b, RectF(0f, 0f, w * k, h.toFloat()))
                val line = Paint().apply { color = Color.CYAN; strokeWidth = maxOf(2f, w * 0.03f) }
                c.drawLine(w * k, 0f, w * k, h.toFloat(), line)
            }
            "tunnel_wipe", "wipe_out", "wipe_in", "star_wipe" -> {
                c.drawBitmap(a, 0f, 0f, p)
                val path = Path()
                val r = hypot(w / 2f, h / 2f) * k
                if (preset == "wipe_in") {
                    path.addRect(w * (0.5f - 0.5f * k), 0f, w * (0.5f + 0.5f * k), h.toFloat(), Path.Direction.CW)
                } else {
                    path.addCircle(w / 2f, h / 2f, r, Path.Direction.CW)
                }
                c.save()
                c.clipPath(path)
                c.drawBitmap(b, 0f, 0f, p)
                c.restore()
            }
            "blinds" -> {
                c.drawBitmap(a, 0f, 0f, p)
                val strips = 8
                val step = w.toFloat() / strips
                for (i in 0 until strips) {
                    val x0 = i * step
                    c.save()
                    c.clipRect(x0, 0f, x0 + step * k, h.toFloat())
                    c.drawBitmap(b, 0f, 0f, p)
                    c.restore()
                }
            }
            "split_horizontal", "split_vertical" -> {
                c.drawBitmap(a, 0f, 0f, p)
                c.save()
                if (preset == "split_horizontal") {
                    c.clipRect(w * (0.5f - 0.5f * k), 0f, w * (0.5f + 0.5f * k), h.toFloat())
                } else {
                    c.clipRect(0f, h * (0.5f - 0.5f * k), w.toFloat(), h * (0.5f + 0.5f * k))
                }
                c.drawBitmap(b, 0f, 0f, p)
                c.restore()
            }
            "glitch", "rgb_error", "dial_up" -> {
                val base = if (k < 0.5f) a else b
                val gl = glitchBitmap(base, 1f - abs(k - 0.5f) * 1.4f, k * 2f)
                c.drawBitmap(gl, 0f, 0f, p)
                gl.recycle()
            }
            else -> {
                c.drawBitmap(a, 0f, 0f, p)
                p.alpha = (k * 255).roundToInt()
                c.drawBitmap(b, 0f, 0f, p)
            }
        }
        return out
    }

    private fun wipeRect(c: Canvas, a: Bitmap, b: Bitmap, rect: RectF) {
        c.drawBitmap(a, 0f, 0f, null)
        c.save()
        c.clipRect(rect)
        c.drawBitmap(b, 0f, 0f, null)
        c.restore()
    }

    private fun drawScaled(c: Canvas, bmp: Bitmap, scale: Float, alpha: Float) {
        val w = c.width.toFloat()
        val h = c.height.toFloat()
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            this.alpha = (alpha.coerceIn(0f, 1f) * 255).roundToInt()
        }
        c.save()
        c.translate(w / 2f, h / 2f)
        c.scale(scale, scale)
        c.drawBitmap(bmp, -w / 2f, -h / 2f, p)
        c.restore()
    }

    private fun hypot(x: Float, y: Float): Float = sqrt(x * x + y * y)

    private fun transformBitmap(src: Bitmap, scale: Float = 1f, rotDeg: Float = 0f, dx: Float = 0f, dy: Float = 0f): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val m = Matrix().apply {
            postTranslate(-src.width / 2f, -src.height / 2f)
            postRotate(rotDeg)
            postScale(scale, scale)
            postTranslate(src.width / 2f + dx, src.height / 2f + dy)
        }
        c.drawBitmap(src, m, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun pixelate(src: Bitmap, block: Int): Bitmap {
        val w = src.width
        val h = src.height
        val sw = maxOf(1, w / block)
        val sh = maxOf(1, h / block)
        val small = Bitmap.createScaledBitmap(src, sw, sh, false)
        val out = Bitmap.createScaledBitmap(small, w, h, false)
        small.recycle()
        return out
    }

    private fun rgbSplit(src: Bitmap, offset: Int, horizontal: Boolean): Bitmap {
        val w = src.width
        val h = src.height
        if (offset <= 0) return src.copy(Bitmap.Config.ARGB_8888, true)
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val xr = if (horizontal) (x - offset).coerceIn(0, w - 1) else x
                val yr = if (horizontal) y else (y - offset).coerceIn(0, h - 1)
                val xb = if (horizontal) (x + offset).coerceIn(0, w - 1) else x
                val yb = if (horizontal) y else (y + offset).coerceIn(0, h - 1)
                val pr = pixels[yr * w + xr]
                val pg = pixels[y * w + x]
                val pb = pixels[yb * w + xb]
                out[y * w + x] = (pg and 0xFF000000.toInt()) or
                    (pr and 0x00FF0000) or
                    (pg and 0x0000FF00) or
                    (pb and 0x000000FF)
            }
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun glitchBitmap(src: Bitmap, k: Float, t: Float): Bitmap {
        val w = src.width
        val h = src.height
        val out = rgbSplit(src, maxOf(1, (w * 0.03f * k).roundToInt()), horizontal = true)
        val c = Canvas(out)
        val slices = 6
        val sliceH = maxOf(2, h / (slices * 2))
        for (i in 0 until slices) {
            val seed = ((i * 73856093) xor (t * 100f).toInt()) and 0x7FFF
            val sy = (seed % maxOf(1, h - sliceH))
            val shift = (((seed % 21) - 10) / 10f) * w * 0.08f * k
            c.save()
            c.clipRect(0f, sy.toFloat(), w.toFloat(), (sy + sliceH).toFloat())
            c.drawBitmap(src, shift, 0f, null)
            c.restore()
        }
        return out
    }

    private fun fastBoxBlur(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val factor = (radius / 3f).coerceIn(1f, 8f)
        val sw = maxOf(2, (w / factor).roundToInt())
        val sh = maxOf(2, (h / factor).roundToInt())
        val down = Bitmap.createScaledBitmap(src, sw, sh, true)
        val up = Bitmap.createScaledBitmap(down, w, h, true)
        down.recycle()
        return up
    }

    private fun addGrain(bmp: Bitmap, amount: Float, monochrome: Boolean) {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val amp = (amount * 1.6f).roundToInt().coerceIn(0, 90)
        var s = 0x1234567
        for (i in pixels.indices) {
            s = s * 1103515245 + 12345
            val px = pixels[i]
            val a = (px ushr 24) and 0xFF
            val dr = ((s ushr 16) % (amp * 2 + 1)) - amp
            val dg = if (monochrome) dr else {
                s = s * 1103515245 + 12345
                ((s ushr 16) % (amp * 2 + 1)) - amp
            }
            val db = if (monochrome) dr else {
                s = s * 1103515245 + 12345
                ((s ushr 16) % (amp * 2 + 1)) - amp
            }
            val r = (((px ushr 16) and 0xFF) + dr).coerceIn(0, 255)
            val g = (((px ushr 8) and 0xFF) + dg).coerceIn(0, 255)
            val b = ((px and 0xFF) + db).coerceIn(0, 255)
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
    }
}
