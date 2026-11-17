package io.github.artcraftandroid.filmcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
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
