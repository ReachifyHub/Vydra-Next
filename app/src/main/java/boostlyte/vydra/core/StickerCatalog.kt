package boostlyte.vydra.core

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class StickerKind(val label: String) {
    SHAPE("Shapes"),
    BADGE("Badges & Arrows"),
    EMOJI("Reactions"),
}

data class StickerDef(
    val id: String,
    val label: String,
    val kind: StickerKind,
    val emoji: String = "",
    val defaultColor: UInt = 0xFFFD6C32u,
    val colorable: Boolean = true,
)

object StickerCatalog {
    val ALL: List<StickerDef> = listOf(
        // Shapes
        StickerDef("circle", "Circle", StickerKind.SHAPE, defaultColor = 0xFFFD6C32u, colorable = true),
        StickerDef("square", "Square", StickerKind.SHAPE, defaultColor = 0xFF3B82F6u, colorable = true),
        StickerDef("rounded_box", "Card", StickerKind.SHAPE, defaultColor = 0xFF10B981u, colorable = true),
        StickerDef("ring", "Ring", StickerKind.SHAPE, defaultColor = 0xFFFACC15u, colorable = true),
        StickerDef("star", "Star", StickerKind.SHAPE, defaultColor = 0xFFFACC15u, colorable = true),
        StickerDef("heart", "Heart", StickerKind.SHAPE, defaultColor = 0xFFEF4444u, colorable = true),
        StickerDef("triangle", "Triangle", StickerKind.SHAPE, defaultColor = 0xFF8B5CF6u, colorable = true),
        StickerDef("hexagon", "Hexagon", StickerKind.SHAPE, defaultColor = 0xFF06B6D4u, colorable = true),
        StickerDef("burst", "Burst", StickerKind.SHAPE, defaultColor = 0xFFF97316u, colorable = true),
        // Badges & Arrows
        StickerDef("arrow_right", "Arrow", StickerKind.BADGE, defaultColor = 0xFFFD6C32u, colorable = true),
        StickerDef("arrow_up", "Up arrow", StickerKind.BADGE, defaultColor = 0xFF22C55Eu, colorable = true),
        StickerDef("arrow_curved", "Curved", StickerKind.BADGE, defaultColor = 0xFFFACC15u, colorable = true),
        StickerDef("speech_bubble", "Bubble", StickerKind.BADGE, defaultColor = 0xFFFFFFFFu, colorable = true),
        StickerDef("highlight_frame", "Focus box", StickerKind.BADGE, defaultColor = 0xFFFACC15u, colorable = true),
        StickerDef("badge_rec", "REC", StickerKind.BADGE, defaultColor = 0xFFEF4444u, colorable = true),
        StickerDef("badge_live", "LIVE", StickerKind.BADGE, defaultColor = 0xFFDC2626u, colorable = true),
        StickerDef("badge_new", "NEW", StickerKind.BADGE, defaultColor = 0xFFFD6C32u, colorable = true),
        // Reactions / Emoji
        StickerDef("emoji_fire", "Fire", StickerKind.EMOJI, emoji = "🔥", colorable = false),
        StickerDef("emoji_sparkles", "Sparkles", StickerKind.EMOJI, emoji = "✨", colorable = false),
        StickerDef("emoji_hundred", "100", StickerKind.EMOJI, emoji = "💯", colorable = false),
        StickerDef("emoji_heart", "Heart", StickerKind.EMOJI, emoji = "❤️", colorable = false),
        StickerDef("emoji_laugh", "Laugh", StickerKind.EMOJI, emoji = "😂", colorable = false),
        StickerDef("emoji_clap", "Clap", StickerKind.EMOJI, emoji = "👏", colorable = false),
        StickerDef("emoji_zap", "Bolt", StickerKind.EMOJI, emoji = "⚡", colorable = false),
        StickerDef("emoji_target", "Target", StickerKind.EMOJI, emoji = "🎯", colorable = false),
        StickerDef("emoji_rocket", "Rocket", StickerKind.EMOJI, emoji = "🚀", colorable = false),
        StickerDef("emoji_check", "Check", StickerKind.EMOJI, emoji = "✅", colorable = false),
    )

    val COLOR_PALETTE: List<UInt> = listOf(
        0xFFFD6C32u,
        0xFFFFFFFFu,
        0xFFFACC15u,
        0xFFEF4444u,
        0xFF22C55Eu,
        0xFF3B82F6u,
        0xFFA855F7u,
        0xFFEC4899u,
        0xFF06B6D4u,
        0xFF111111u,
    )

    fun find(id: String): StickerDef? = ALL.firstOrNull { it.id == id }

    /**
     * Draws [stickerId] centered at (0, 0) inside a square of [sizePx] x [sizePx].
     */
    fun drawSticker(canvas: Canvas, stickerId: String, colorArgb: Int, sizePx: Float) {
        val def = find(stickerId) ?: ALL.first()
        val s = sizePx.coerceAtLeast(8f)
        val half = s * 0.44f

        if (def.kind == StickerKind.EMOJI && def.emoji.isNotEmpty()) {
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = s * 0.74f
                textAlign = Paint.Align.CENTER
                color = Color.WHITE
            }
            val fm = textPaint.fontMetrics
            val cy = -(fm.ascent + fm.descent) * 0.5f
            canvas.drawText(def.emoji, 0f, cy, textPaint)
            return
        }

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = colorArgb
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (s * 0.085f).coerceAtLeast(2f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = colorArgb
        }

        when (def.id) {
            "circle" -> canvas.drawCircle(0f, 0f, half, fillPaint)
            "ring" -> canvas.drawCircle(0f, 0f, half * 0.92f, strokePaint)
            "square" -> canvas.drawRect(-half, -half, half, half, fillPaint)
            "rounded_box" -> {
                val r = RectF(-half, -half * 0.76f, half, half * 0.76f)
                canvas.drawRoundRect(r, s * 0.14f, s * 0.14f, fillPaint)
            }
            "triangle" -> {
                val p = Path().apply {
                    moveTo(0f, -half)
                    lineTo(half * 0.95f, half * 0.82f)
                    lineTo(-half * 0.95f, half * 0.82f)
                    close()
                }
                canvas.drawPath(p, fillPaint)
            }
            "hexagon" -> {
                canvas.drawPath(regularPolygonPath(6, half, -PI / 2.0), fillPaint)
            }
            "star" -> {
                canvas.drawPath(starPath(5, half, half * 0.44f), fillPaint)
            }
            "burst" -> {
                canvas.drawPath(starPath(12, half, half * 0.64f), fillPaint)
            }
            "heart" -> {
                val p = Path().apply {
                    moveTo(0f, half * 0.86f)
                    cubicTo(-half * 1.15f, half * 0.12f, -half * 0.92f, -half * 0.92f, 0f, -half * 0.28f)
                    cubicTo(half * 0.92f, -half * 0.92f, half * 1.15f, half * 0.12f, 0f, half * 0.86f)
                    close()
                }
                canvas.drawPath(p, fillPaint)
            }
            "arrow_right" -> {
                val p = Path().apply {
                    moveTo(-half, -half * 0.24f)
                    lineTo(half * 0.2f, -half * 0.24f)
                    lineTo(half * 0.2f, -half * 0.65f)
                    lineTo(half, 0f)
                    lineTo(half * 0.2f, half * 0.65f)
                    lineTo(half * 0.2f, half * 0.24f)
                    lineTo(-half, half * 0.24f)
                    close()
                }
                canvas.drawPath(p, fillPaint)
            }
            "arrow_up" -> {
                val p = Path().apply {
                    moveTo(0f, -half)
                    lineTo(half * 0.65f, -half * 0.2f)
                    lineTo(half * 0.24f, -half * 0.2f)
                    lineTo(half * 0.24f, half)
                    lineTo(-half * 0.24f, half)
                    lineTo(-half * 0.24f, -half * 0.2f)
                    lineTo(-half * 0.65f, -half * 0.2f)
                    close()
                }
                canvas.drawPath(p, fillPaint)
            }
            "arrow_curved" -> {
                val shaft = Path().apply {
                    moveTo(-half * 0.85f, half * 0.55f)
                    quadTo(-half * 0.5f, -half * 0.62f, half * 0.68f, -half * 0.3f)
                }
                canvas.drawPath(shaft, strokePaint)
                val head = Path().apply {
                    moveTo(half * 0.85f, -half * 0.22f)
                    lineTo(half * 0.34f, -half * 0.62f)
                    lineTo(half * 0.44f, half * 0.08f)
                    close()
                }
                canvas.drawPath(head, fillPaint)
            }
            "speech_bubble" -> {
                val r = RectF(-half, -half * 0.72f, half, half * 0.44f)
                val p = Path().apply {
                    addRoundRect(r, s * 0.14f, s * 0.14f, Path.Direction.CW)
                    moveTo(-half * 0.38f, half * 0.42f)
                    lineTo(-half * 0.62f, half * 0.86f)
                    lineTo(-half * 0.02f, half * 0.42f)
                    close()
                }
                canvas.drawPath(p, fillPaint)
            }
            "highlight_frame" -> {
                val box = RectF(-half * 0.92f, -half * 0.68f, half * 0.92f, half * 0.68f)
                val c = s * 0.22f
                val cornerPaint = Paint(strokePaint).apply { strokeWidth = (s * 0.075f).coerceAtLeast(2f) }
                // 4 corner brackets
                val corners = Path().apply {
                    // Top-left
                    moveTo(box.left, box.top + c)
                    lineTo(box.left, box.top)
                    lineTo(box.left + c, box.top)
                    // Top-right
                    moveTo(box.right - c, box.top)
                    lineTo(box.right, box.top)
                    lineTo(box.right, box.top + c)
                    // Bottom-right
                    moveTo(box.right, box.bottom - c)
                    lineTo(box.right, box.bottom)
                    lineTo(box.right - c, box.bottom)
                    // Bottom-left
                    moveTo(box.left + c, box.bottom)
                    lineTo(box.left, box.bottom)
                    lineTo(box.left, box.bottom - c)
                }
                canvas.drawPath(corners, cornerPaint)
            }
            "badge_rec", "badge_live", "badge_new" -> {
                val pill = RectF(-half, -half * 0.44f, half, half * 0.44f)
                canvas.drawRoundRect(pill, half * 0.24f, half * 0.24f, fillPaint)
                val lum = 0.299 * Color.red(colorArgb) + 0.587 * Color.green(colorArgb) + 0.114 * Color.blue(colorArgb)
                val fg = if (lum > 160.0) Color.BLACK else Color.WHITE
                val labelText = when (def.id) {
                    "badge_rec" -> "• REC"
                    "badge_live" -> "LIVE"
                    else -> "NEW"
                }
                val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = fg
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    textSize = min(s * 0.26f, half * 0.54f)
                    textAlign = Paint.Align.CENTER
                }
                val fm = tp.fontMetrics
                canvas.drawText(labelText, 0f, -(fm.ascent + fm.descent) * 0.5f, tp)
            }
            else -> canvas.drawCircle(0f, 0f, half, fillPaint)
        }
    }

    private fun regularPolygonPath(sides: Int, radius: Float, startAngle: Double): Path {
        val p = Path()
        for (i in 0 until sides) {
            val a = startAngle + i * (2.0 * PI / sides)
            val x = (radius * cos(a)).toFloat()
            val y = (radius * sin(a)).toFloat()
            if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
        }
        p.close()
        return p
    }

    private fun starPath(points: Int, outerR: Float, innerR: Float): Path {
        val p = Path()
        val total = points * 2
        for (i in 0 until total) {
            val r = if (i % 2 == 0) outerR else innerR
            val a = -PI / 2.0 + i * (PI / points)
            val x = (r * cos(a)).toFloat()
            val y = (r * sin(a)).toFloat()
            if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
        }
        p.close()
        return p
    }
}
