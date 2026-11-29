package boostlyte.vydra.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader

data class LookSpec(
    val id: String,
    val name: String,
    val temperature: Double = 0.0,
    val tint: Double = 0.0,
    val exposure: Double = 0.0,
    val contrast: Double = 0.0,
    val highlights: Double = 0.0,
    val shadows: Double = 0.0,
    val whites: Double = 0.0,
    val blacks: Double = 0.0,
    val saturation: Double = 0.0,
    val vibrance: Double = 0.0,
    val fade: Double = 0.0,
    val sharpen: Double = 0.0,
    val shadowTint: FloatArray = floatArrayOf(0f, 0f, 0f),
    val highlightTint: FloatArray = floatArrayOf(0f, 0f, 0f),
    val vignette: Double = 0.0,
    val grain: Double = 0.0,
)

data class EffectSpec(
    val id: String,
    val name: String,
)

data class TransitionSpec(
    val id: String,
    val name: String,
)

data class TextPresetSpec(
    val id: String,
    val name: String,
    val font: String,
    val fontStyle: String,
    val color: UInt,
    val background: UInt?,
    val stroke: UInt?,
    val shadow: Boolean,
)

data class KenBurnsSpec(
    val id: String,
    val startZoom: Float,
    val endZoom: Float,
    val startPanX: Float,
    val endPanX: Float,
    val startPanY: Float,
    val endPanY: Float,
)

data class KenBurnsTransform(
    val scale: Float,
    val panX: Float,
    val panY: Float,
)

data class ClipAnimTransform(
    val alpha: Float = 1f,
    val scale: Float = 1f,
    val offsetXFrac: Float = 0f,
    val offsetYFrac: Float = 0f,
    val rotationDeg: Float = 0f,
)

object PresetsCatalog {
    val LOOKS: List<LookSpec> = listOf(
        LookSpec("colorful", "Colorful", saturation = 35.0, vibrance = 25.0, contrast = 10.0),
        LookSpec("warm", "Warm", temperature = 30.0, tint = 5.0, saturation = 5.0),
        LookSpec("cool", "Cool", temperature = -30.0, tint = -3.0),
        LookSpec("washed_out", "Washed out", contrast = -30.0, blacks = 30.0, fade = 35.0, saturation = -25.0),
        LookSpec("grainy", "Grainy", grain = 18.0, contrast = 10.0, saturation = -10.0),
        LookSpec("details", "Details", sharpen = 45.0, contrast = 20.0, highlights = -15.0, shadows = 15.0),
        LookSpec(
            "vacation", "Vacation", temperature = 15.0, saturation = 25.0, exposure = 0.15,
            highlightTint = floatArrayOf(0.08f, 0.05f, -0.06f),
            shadowTint = floatArrayOf(-0.06f, 0.02f, 0.06f),
        ),
        LookSpec("cool_light", "Cool light", temperature = -20.0, exposure = 0.25, contrast = -10.0, highlights = 10.0),
        LookSpec("flat_green", "Flat & green", tint = -20.0, contrast = -25.0, saturation = -15.0, fade = 15.0, shadowTint = floatArrayOf(-0.03f, 0.05f, -0.02f)),
        LookSpec("vignette", "Vignette", vignette = -1.8, contrast = 5.0),
        LookSpec("noir", "Noir film", saturation = -100.0, contrast = 35.0, grain = 8.0),
        LookSpec("natural", "Natural", vibrance = 15.0, contrast = 5.0, shadows = 10.0),
        LookSpec(
            "moody", "Moody", exposure = -0.2, contrast = 25.0, saturation = -25.0, temperature = -8.0,
            shadowTint = floatArrayOf(-0.03f, -0.01f, 0.06f), vignette = -1.0,
        ),
        LookSpec("dramatic", "Dramatic", contrast = 45.0, highlights = -30.0, shadows = -20.0, vibrance = 10.0, vignette = -1.2),
        LookSpec("sunset", "Sunset", temperature = 45.0, tint = 12.0, saturation = 15.0, highlightTint = floatArrayOf(0.1f, 0.03f, -0.08f)),
        LookSpec("twilight", "Twilight", temperature = -35.0, tint = 18.0, exposure = -0.15, shadowTint = floatArrayOf(0.03f, -0.03f, 0.07f)),
        LookSpec("grainy_vcr", "Grainy VCR", grain = 25.0, saturation = -20.0, fade = 25.0, tint = 6.0, sharpen = -20.0),
        LookSpec("amber", "Amber", temperature = 35.0, saturation = -10.0, contrast = 10.0, highlightTint = floatArrayOf(0.09f, 0.05f, -0.08f)),
        LookSpec("dusk", "Dusk", exposure = -0.25, temperature = 15.0, tint = 10.0, contrast = 15.0, vignette = -0.8),
        LookSpec("vintage_film", "Vintage film", fade = 40.0, temperature = 18.0, saturation = -30.0, grain = 10.0, shadowTint = floatArrayOf(0.05f, 0.02f, -0.04f)),
        LookSpec("aged", "Aged", saturation = -55.0, temperature = 25.0, fade = 30.0, grain = 14.0, vignette = -1.2),
        LookSpec("bright", "Bright", exposure = 0.45, shadows = 20.0, contrast = -5.0),
        LookSpec("cool_matte", "Cool matte", temperature = -18.0, fade = 35.0, contrast = -15.0, saturation = -10.0),
        LookSpec(
            "mix", "Mix",
            shadowTint = floatArrayOf(-0.06f, 0.02f, 0.06f),
            highlightTint = floatArrayOf(0.08f, 0.03f, -0.06f),
            contrast = 15.0, saturation = 10.0,
        ),
        LookSpec("contrast", "Contrast", contrast = 55.0, blacks = -15.0, whites = 15.0),
        LookSpec("matte", "Matte", fade = 45.0, contrast = -15.0),
        LookSpec("red_lift", "Red lift", shadowTint = floatArrayOf(0.08f, -0.02f, -0.02f), tint = 8.0, saturation = 10.0),
        LookSpec("soft_mist", "Soft mist", exposure = 0.2, contrast = -35.0, highlights = 20.0, fade = 20.0, sharpen = -30.0),
        LookSpec(
            "cinematic", "Cinematic", contrast = 20.0, saturation = -10.0,
            shadowTint = floatArrayOf(-0.06f, 0.02f, 0.06f),
            highlightTint = floatArrayOf(0.05f, 0.02f, -0.04f),
            vignette = -0.8,
        ),
        LookSpec("instant", "Instant", fade = 25.0, temperature = 12.0, tint = 6.0, highlights = -20.0, saturation = -10.0, vignette = -0.6),
        LookSpec("vivid", "Vivid", saturation = 50.0, vibrance = 30.0, contrast = 15.0),
    )

    val EFFECTS: List<EffectSpec> = listOf(
        EffectSpec("grow", "Grow"),
        EffectSpec("shrink", "Shrink"),
        EffectSpec("pulse", "Pulse"),
        EffectSpec("easy_shake", "Easy shake"),
        EffectSpec("impact_shake", "Impact shake"),
        EffectSpec("pulse_shake", "Pulse shake"),
        EffectSpec("digital", "Digital"),
        EffectSpec("glitchy", "Glitchy"),
        EffectSpec("rgb_drift", "RGB drift"),
        EffectSpec("rgb_pulse", "RGB pulse"),
        EffectSpec("rgb_flicker", "RGB flicker"),
        EffectSpec("soft_leak", "Soft leak"),
        EffectSpec("warm_flare", "Warm flare"),
        EffectSpec("dreamy", "Dreamy"),
        EffectSpec("retro_screen", "Retro screen"),
        EffectSpec("security", "Security"),
        EffectSpec("tube_glow", "Tube glow"),
        EffectSpec("gold_bokeh", "Gold bokeh"),
        EffectSpec("bokeh", "Bokeh"),
        EffectSpec("chroma_blur", "Chroma blur"),
        EffectSpec("gaussian", "Gaussian"),
        EffectSpec("bokeh_blur", "Bokeh blur"),
        EffectSpec("eye_focus", "Eye focus"),
    )

    val TRANSITIONS: List<TransitionSpec> = listOf(
        TransitionSpec("dissolve", "Dissolve"),
        TransitionSpec("push_up", "Push up"),
        TransitionSpec("push_down", "Push down"),
        TransitionSpec("push_left", "Push left"),
        TransitionSpec("push_right", "Push right"),
        TransitionSpec("zoom_in", "Zoom in"),
        TransitionSpec("zoom_out", "Zoom out"),
        TransitionSpec("twist_left", "Twist left"),
        TransitionSpec("twist_right", "Twist right"),
        TransitionSpec("spin_left", "Spin left"),
        TransitionSpec("spin_right", "Spin right"),
        TransitionSpec("flash_white", "Flash white"),
        TransitionSpec("flash_color", "Flash color"),
        TransitionSpec("flash_blur", "Flash blur"),
        TransitionSpec("light_leak", "Light leak"),
        TransitionSpec("film_leak", "Film leak"),
        TransitionSpec("pink_light", "Pink light"),
        TransitionSpec("green_light", "Green light"),
        TransitionSpec("glitch", "Glitch"),
        TransitionSpec("rgb_error", "RGB error"),
        TransitionSpec("dial_up", "Dial up"),
        TransitionSpec("tunnel_wipe", "Tunnel wipe"),
        TransitionSpec("star_wipe", "Star wipe"),
        TransitionSpec("soft_wipe", "Soft wipe"),
        TransitionSpec("gold_bokeh", "Gold bokeh"),
        TransitionSpec("fade", "Fade"),
        TransitionSpec("color_fade", "Color fade"),
        TransitionSpec("duo_color", "Duo color"),
        TransitionSpec("blur_dissolve", "Blur dissolve"),
        TransitionSpec("wipe_up", "Wipe up"),
        TransitionSpec("wipe_down", "Wipe down"),
        TransitionSpec("wipe_left", "Wipe left"),
        TransitionSpec("wipe_right", "Wipe right"),
        TransitionSpec("stroke_wipe", "Stroke wipe"),
        TransitionSpec("wipe_out", "Wipe out"),
        TransitionSpec("wipe_in", "Wipe in"),
        TransitionSpec("blinds", "Blinds"),
        TransitionSpec("split_horizontal", "Split horizontal"),
        TransitionSpec("split_vertical", "Split vertical"),
        TransitionSpec("side_blur", "Side blur"),
        TransitionSpec("straight_blur", "Straight blur"),
        TransitionSpec("kaleido_left", "Kaleido left"),
        TransitionSpec("kaleido_right", "Kaleido right"),
        TransitionSpec("mandala_left", "Mandala left"),
        TransitionSpec("mandala_right", "Mandala right"),
        TransitionSpec("chroma_zoom", "Chroma zoom"),
        TransitionSpec("chroma_burn", "Chroma burn"),
        TransitionSpec("warp_in", "Warp in"),
        TransitionSpec("warp_out", "Warp out"),
        TransitionSpec("cross_zoom", "Cross zoom"),
    )

    val TEXT_PRESETS: List<TextPresetSpec> = listOf(
        TextPresetSpec("classic", "Classic", "Inter", "SemiBold", 0xFFFFFFFFu, null, null, true),
        TextPresetSpec("serif", "Serif", "Noto Serif", "Regular", 0xFFFFFFFFu, 0xCC121212u, null, false),
        TextPresetSpec("paper", "Paper", "Noto Serif", "Regular", 0xFF111111u, 0xFFFFFFFFu, null, false),
        TextPresetSpec("marker", "Marker", "Inter", "Bold", 0xFFFFFFFFu, 0xFFE8A400u, null, false),
        TextPresetSpec("terminal", "Terminal", "JetBrains Mono", "Regular", 0xFFF2F2F2u, 0xFF111111u, null, false),
        TextPresetSpec("pop", "Pop", "Inter", "Bold", 0xFFFFFFFFu, 0xFFE02A6Au, null, false),
        TextPresetSpec("night", "Night", "Inter", "SemiBold", 0xFF8FB4FFu, 0xFF161A40u, null, false),
        TextPresetSpec("outline", "Outline", "Inter", "Bold", 0xFFFFFFFFu, null, 0xFF000000u, false),
        TextPresetSpec("sunny", "Sunny", "Inter", "Bold", 0xFFFFD60Au, null, 0xFF1A1A1Au, true),
        TextPresetSpec("soft", "Soft", "Inter", "Medium", 0xFF1B1B1Bu, 0xCCFFF4E6u, null, false),
    )

    fun findLook(id: String): LookSpec? = LOOKS.firstOrNull { it.id == id }
    fun findEffect(id: String): EffectSpec? = EFFECTS.firstOrNull { it.id == id }
    fun findTransition(id: String): TransitionSpec? = TRANSITIONS.firstOrNull { it.id == id }
    fun findTextPreset(id: String): TextPresetSpec? = TEXT_PRESETS.firstOrNull { it.id == id }

    fun plainTextStyle(own: TextStyle): TextStyle = own.copy(
        font = "Inter",
        fontStyle = "SemiBold",
        color = 0xFFFFFFFFu,
        background = null,
        stroke = null,
        shadow = false,
    )

    fun presetTextStyle(id: String, own: TextStyle): TextStyle? {
        val p = findTextPreset(id) ?: return null
        return own.copy(
            font = p.font,
            fontStyle = p.fontStyle,
            color = p.color,
            background = p.background,
            stroke = p.stroke,
            shadow = p.shadow,
        )
    }

    val KEN_BURNS: List<KenBurnsSpec> = listOf(
        KenBurnsSpec("kb_zoom_in", 1.03f, 1.15f, 0.0f, 0.0f, 0.15f, -0.15f),
        KenBurnsSpec("kb_zoom_out", 1.16f, 1.04f, 0.0f, 0.0f, -0.15f, 0.15f),
        KenBurnsSpec("kb_pan_right", 1.12f, 1.14f, -0.82f, 0.82f, 0.0f, 0.0f),
        KenBurnsSpec("kb_pan_left", 1.12f, 1.14f, 0.82f, -0.82f, 0.0f, 0.0f),
        KenBurnsSpec("kb_pan_up", 1.13f, 1.15f, 0.0f, 0.0f, 0.82f, -0.82f),
        KenBurnsSpec("kb_pan_down", 1.13f, 1.15f, 0.0f, 0.0f, -0.82f, 0.82f),
        KenBurnsSpec("kb_diag_in_ne", 1.04f, 1.16f, -0.68f, 0.68f, 0.68f, -0.68f),
        KenBurnsSpec("kb_diag_out_sw", 1.16f, 1.04f, 0.68f, -0.68f, -0.68f, 0.68f),
        KenBurnsSpec("kb_diag_in_nw", 1.04f, 1.16f, 0.68f, -0.68f, 0.68f, -0.68f),
        KenBurnsSpec("kb_diag_out_se", 1.16f, 1.04f, -0.68f, 0.68f, -0.68f, 0.68f),
    )

    fun findKenBurns(id: String): KenBurnsSpec? = KEN_BURNS.firstOrNull { it.id == id }

    /**
     * Computes duration-normalized Ken Burns scale and pixel pan offsets for [progress] in 0f..1f.
     * Guarantees rendered edges stay outside [outW] x [outH] so no black borders appear.
     */
    fun computeKenBurnsTransform(
        motionId: String,
        progress: Float,
        baseWidth: Float,
        baseHeight: Float,
        outW: Float,
        outH: Float,
        userScale: Float = 1f,
    ): KenBurnsTransform {
        val spec = findKenBurns(motionId) ?: return KenBurnsTransform(1f, 0f, 0f)
        val p = progress.coerceIn(0f, 1f)
        // Blend smoothstep with linear velocity so motion starts/stops gently without stalling
        val smooth = p * p * (3f - 2f * p)
        val t = 0.25f * smooth + 0.75f * p
        val kbZoom = spec.startZoom + (spec.endZoom - spec.startZoom) * t
        val panFracX = (spec.startPanX + (spec.endPanX - spec.startPanX) * t).coerceIn(-0.92f, 0.92f)
        val panFracY = (spec.startPanY + (spec.endPanY - spec.startPanY) * t).coerceIn(-0.92f, 0.92f)

        val bw = baseWidth.coerceAtLeast(1f)
        val bh = baseHeight.coerceAtLeast(1f)
        val coverScale = kotlin.math.max(1f, kotlin.math.max(outW / bw, outH / bh))
        val effectiveFactor = coverScale * kbZoom
        val drawnW = bw * effectiveFactor * userScale.coerceAtLeast(0.1f)
        val drawnH = bh * effectiveFactor * userScale.coerceAtLeast(0.1f)
        val maxPanX = kotlin.math.max(0f, (drawnW - outW) / 2f)
        val maxPanY = kotlin.math.max(0f, (drawnH - outH) / 2f)

        return KenBurnsTransform(
            scale = effectiveFactor,
            panX = panFracX * maxPanX,
            panY = panFracY * maxPanY,
        )
    }

    val CLIP_ANIMATIONS: List<PresetInfo> = listOf(
        PresetInfo("fade", "Fade"),
        PresetInfo("slide_left", "Slide left"),
        PresetInfo("slide_right", "Slide right"),
        PresetInfo("slide_up", "Slide up"),
        PresetInfo("slide_down", "Slide down"),
        PresetInfo("zoom_in", "Zoom in"),
        PresetInfo("zoom_out", "Zoom out"),
        PresetInfo("pop", "Pop"),
        PresetInfo("spin", "Spin"),
    )

    fun findClipAnimation(id: String): PresetInfo? = CLIP_ANIMATIONS.firstOrNull { it.id == id }

    fun computeClipAnimation(
        animIn: String,
        animInDuration: Long,
        animOut: String,
        animOutDuration: Long,
        relTimeTicks: Long,
        clipDurationTicks: Long,
    ): ClipAnimTransform {
        if (clipDurationTicks <= 0L) return ClipAnimTransform()
        var alpha = 1f
        var scale = 1f
        var offX = 0f
        var offY = 0f
        var rot = 0f

        val clampedRel = relTimeTicks.coerceIn(0L, clipDurationTicks)

        if (animIn.isNotEmpty() && animInDuration > 0L) {
            val dur = animInDuration.coerceAtMost(clipDurationTicks).coerceAtLeast(1L)
            if (clampedRel < dur) {
                val p = (clampedRel.toDouble() / dur.toDouble()).toFloat().coerceIn(0f, 1f)
                val inv = 1f - p
                val easeOut = 1f - inv * inv * inv
                val rem = 1f - easeOut
                when (animIn) {
                    "fade" -> alpha *= easeOut
                    "slide_left" -> { offX += rem; alpha *= (0.35f + 0.65f * easeOut) }
                    "slide_right" -> { offX -= rem; alpha *= (0.35f + 0.65f * easeOut) }
                    "slide_up" -> { offY += rem; alpha *= (0.35f + 0.65f * easeOut) }
                    "slide_down" -> { offY -= rem; alpha *= (0.35f + 0.65f * easeOut) }
                    "zoom_in" -> { scale *= (0.35f + 0.65f * easeOut); alpha *= easeOut }
                    "zoom_out" -> { scale *= (1.45f - 0.45f * easeOut); alpha *= easeOut }
                    "pop" -> {
                        val s = if (p < 0.72f) {
                            val k = p / 0.72f
                            0.2f + 0.92f * (1f - (1f - k) * (1f - k))
                        } else {
                            val k = (p - 0.72f) / 0.28f
                            1.12f - 0.12f * k
                        }
                        scale *= s
                        alpha *= (p / 0.3f).coerceIn(0f, 1f)
                    }
                    "spin" -> {
                        rot += -180f * rem
                        scale *= (0.4f + 0.6f * easeOut)
                        alpha *= easeOut
                    }
                }
            }
        }

        if (animOut.isNotEmpty() && animOutDuration > 0L) {
            val dur = animOutDuration.coerceAtMost(clipDurationTicks).coerceAtLeast(1L)
            val outStart = (clipDurationTicks - dur).coerceAtLeast(0L)
            if (clampedRel >= outStart) {
                val p = ((clampedRel - outStart).toDouble() / dur.toDouble()).toFloat().coerceIn(0f, 1f)
                val easeIn = p * p * p
                when (animOut) {
                    "fade" -> alpha *= (1f - easeIn)
                    "slide_left" -> { offX -= easeIn; alpha *= (1f - 0.65f * easeIn) }
                    "slide_right" -> { offX += easeIn; alpha *= (1f - 0.65f * easeIn) }
                    "slide_up" -> { offY -= easeIn; alpha *= (1f - 0.65f * easeIn) }
                    "slide_down" -> { offY += easeIn; alpha *= (1f - 0.65f * easeIn) }
                    "zoom_in" -> { scale *= (1f + 0.45f * easeIn); alpha *= (1f - easeIn) }
                    "zoom_out" -> { scale *= (1f - 0.65f * easeIn); alpha *= (1f - easeIn) }
                    "pop" -> {
                        val s = if (p < 0.28f) 1f + 0.12f * (p / 0.28f) else (1.12f * (1f - (p - 0.28f) / 0.72f)).coerceAtLeast(0.1f)
                        scale *= s
                        alpha *= (1f - p * p)
                    }
                    "spin" -> {
                        rot += 180f * easeIn
                        scale *= (1f - 0.6f * easeIn)
                        alpha *= (1f - easeIn)
                    }
                }
            }
        }

        return ClipAnimTransform(
            alpha = alpha.coerceIn(0f, 1f),
            scale = scale.coerceIn(0.05f, 3f),
            offsetXFrac = offX,
            offsetYFrac = offY,
            rotationDeg = rot,
        )
    }

    /** Procedural demo scene bitmaps used by effect & transition picker previews. */
    fun demoSceneBitmap(kind: String, size: Int): Bitmap {
        val s = size.coerceIn(16, 256)
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        when (kind) {
            "sunset" -> {
                p.shader = LinearGradient(
                    0f, 0f, 0f, s * 0.62f,
                    intArrayOf(0xFF1F274D.toInt(), 0xFFB84B6E.toInt(), 0xFFFF9E54.toInt()),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, s.toFloat(), s * 0.62f, p)
                p.shader = RadialGradient(s * 0.5f, s * 0.55f, s * 0.25f, 0xFFFFF1A8.toInt(), 0x00FF9E54, Shader.TileMode.CLAMP)
                canvas.drawCircle(s * 0.5f, s * 0.55f, s * 0.25f, p)
                p.shader = LinearGradient(
                    0f, s * 0.62f, 0f, s.toFloat(),
                    intArrayOf(0xFF284870.toInt(), 0xFF0E1B30.toInt()),
                    null,
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, s * 0.62f, s.toFloat(), s.toFloat(), p)
                p.shader = null
                p.color = 0x99FFD27D.toInt()
                canvas.drawOval(s * 0.36f, s * 0.63f, s * 0.64f, s * 0.92f, p)
            }
            "dunes" -> {
                p.shader = LinearGradient(
                    0f, 0f, 0f, s * 0.55f,
                    intArrayOf(0xFF3E6898.toInt(), 0xFFF4BD83.toInt()),
                    null,
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, s.toFloat(), s * 0.6f, p)
                p.shader = null
                p.color = 0xFFD98744.toInt()
                val hill1 = Path().apply {
                    moveTo(0f, s * 0.62f)
                    quadTo(s * 0.35f, s * 0.44f, s.toFloat(), s * 0.68f)
                    lineTo(s.toFloat(), s.toFloat())
                    lineTo(0f, s.toFloat())
                    close()
                }
                canvas.drawPath(hill1, p)
                p.color = 0xFF9C5427.toInt()
                val hill2 = Path().apply {
                    moveTo(0f, s * 0.80f)
                    quadTo(s * 0.6f, s * 0.58f, s.toFloat(), s * 0.78f)
                    lineTo(s.toFloat(), s.toFloat())
                    lineTo(0f, s.toFloat())
                    close()
                }
                canvas.drawPath(hill2, p)
            }
            else -> { // aurora
                p.shader = LinearGradient(
                    0f, 0f, 0f, s.toFloat(),
                    intArrayOf(0xFF071124.toInt(), 0xFF0B2742.toInt(), 0xFF06101B.toInt()),
                    null,
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, s.toFloat(), s.toFloat(), p)
                p.shader = LinearGradient(
                    0f, s * 0.15f, s.toFloat(), s * 0.55f,
                    intArrayOf(0x0022F4A8, 0xCC2BE8A5.toInt(), 0xAA6A66FF.toInt(), 0x0022F4A8),
                    null,
                    Shader.TileMode.CLAMP,
                )
                val band = Path().apply {
                    moveTo(0f, s * 0.45f)
                    cubicTo(s * 0.3f, s * 0.15f, s * 0.7f, s * 0.6f, s.toFloat(), s * 0.25f)
                    lineTo(s.toFloat(), s * 0.55f)
                    cubicTo(s * 0.7f, s * 0.82f, s * 0.3f, s * 0.4f, 0f, s * 0.68f)
                    close()
                }
                canvas.drawPath(band, p)
                p.shader = null
                p.color = 0xFF080E16.toInt()
                val peaks = Path().apply {
                    moveTo(0f, s * 0.78f)
                    lineTo(s * 0.28f, s * 0.62f)
                    lineTo(s * 0.55f, s * 0.76f)
                    lineTo(s * 0.82f, s * 0.64f)
                    lineTo(s.toFloat(), s * 0.75f)
                    lineTo(s.toFloat(), s.toFloat())
                    lineTo(0f, s.toFloat())
                    close()
                }
                canvas.drawPath(peaks, p)
                p.color = Color.WHITE
                for ((sx, sy) in listOf(0.18f to 0.16f, 0.44f to 0.11f, 0.72f to 0.20f, 0.86f to 0.12f)) {
                    canvas.drawCircle(s * sx, s * sy, (s * 0.012f).coerceAtLeast(1f), p)
                }
            }
        }
        return bmp
    }
}

fun filterPresets(): List<PresetInfo> = PresetsCatalog.LOOKS.map { PresetInfo(it.id, it.name) }

fun effectPresets(): List<PresetInfo> = PresetsCatalog.EFFECTS.map { PresetInfo(it.id, it.name) }

fun transitionPresets(): List<PresetInfo> = PresetsCatalog.TRANSITIONS.map { PresetInfo(it.id, it.name) }

fun textPresets(): List<PresetInfo> = PresetsCatalog.TEXT_PRESETS.map { PresetInfo(it.id, it.name) }

fun clipAnimationPresets(): List<PresetInfo> = PresetsCatalog.CLIP_ANIMATIONS

fun effectSample(effect: String, amount: Double, maxSide: UInt): Frame {
    if (effect.isNotEmpty() && PresetsCatalog.findEffect(effect) == null) {
        throw MobileException("Unknown effect $effect.")
    }
    val side = maxSide.toInt().coerceIn(16, 192)
    val base = PresetsCatalog.demoSceneBitmap("sunset", side)
    val amt = if (amount.isFinite()) amount.coerceIn(0.0, 100.0) else 50.0
    val out = if (effect.isEmpty()) base else PixelEffects.applyEffect(base, effect, amt, 0.7, recycleInput = true)
    return FrameUtils.bitmapToFrame(out, (0.7 * TPS).toLong(), recycle = true)
}

fun transitionSample(preset: String, progress: Double, maxSide: UInt): Frame {
    if (preset.isNotEmpty() && PresetsCatalog.findTransition(preset) == null) {
        throw MobileException("Unknown transition $preset.")
    }
    val side = maxSide.toInt().coerceIn(16, 192)
    val a = PresetsCatalog.demoSceneBitmap("dunes", side)
    val b = PresetsCatalog.demoSceneBitmap("aurora", side)
    val k = if (progress.isFinite()) progress.coerceIn(0.0, 1.0) else 0.4
    val out = if (preset.isEmpty()) {
        b.also { a.recycle() }
    } else {
        PixelEffects.applyTransition(a, b, preset, k.toFloat()).also {
            a.recycle()
            b.recycle()
        }
    }
    val time = (k * TPS).toLong()
    return FrameUtils.bitmapToFrame(out, time, recycle = true)
}
