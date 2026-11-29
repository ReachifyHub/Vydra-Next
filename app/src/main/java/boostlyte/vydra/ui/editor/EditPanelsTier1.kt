package boostlyte.vydra.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import boostlyte.vydra.core.AdjustSettings
import boostlyte.vydra.core.CanvasBgMode
import boostlyte.vydra.core.CanvasBgSettings
import boostlyte.vydra.core.ClipInfo
import boostlyte.vydra.core.ClipKind
import boostlyte.vydra.core.CropRect
import boostlyte.vydra.core.PresetsCatalog
import boostlyte.vydra.core.TPS
import boostlyte.vydra.core.clipAnimationPresets
import boostlyte.vydra.engine.toBitmap
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcSize
import boostlyte.vydra.ui.FcSlider
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.GlyphIcon
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.PanelAction
import boostlyte.vydra.ui.PresetTile
import boostlyte.vydra.ui.SelectChip
import boostlyte.vydra.ui.SliderRow
import boostlyte.vydra.ui.ToolPanel
import boostlyte.vydra.ui.glyph
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.withContext

private data class AdjustParam(
    val id: String,
    val label: String,
    val bipolar: Boolean,
    val get: (AdjustSettings) -> Double,
    val set: (AdjustSettings, Double) -> AdjustSettings,
)

private val ADJUST_PARAMS = listOf(
    AdjustParam("brightness", "Brightness", true, { it.brightness }, { s, v -> s.copy(brightness = v) }),
    AdjustParam("contrast", "Contrast", true, { it.contrast }, { s, v -> s.copy(contrast = v) }),
    AdjustParam("saturation", "Saturation", true, { it.saturation }, { s, v -> s.copy(saturation = v) }),
    AdjustParam("highlights", "Highlights", true, { it.highlights }, { s, v -> s.copy(highlights = v) }),
    AdjustParam("shadows", "Shadows", true, { it.shadows }, { s, v -> s.copy(shadows = v) }),
    AdjustParam("temperature", "Temp", true, { it.temperature }, { s, v -> s.copy(temperature = v) }),
    AdjustParam("tint", "Tint", true, { it.tint }, { s, v -> s.copy(tint = v) }),
    AdjustParam("sharpen", "Sharpen", false, { it.sharpen }, { s, v -> s.copy(sharpen = v) }),
    AdjustParam("vignette", "Vignette", false, { it.vignette }, { s, v -> s.copy(vignette = v) }),
    AdjustParam("fade", "Fade", false, { it.fade }, { s, v -> s.copy(fade = v) }),
    AdjustParam("grain", "Grain", false, { it.grain }, { s, v -> s.copy(grain = v) }),
)

@Composable
fun AdjustPanel(ed: EditorController, c: ClipInfo, close: () -> Unit, modifier: Modifier = Modifier) {
    var adj by remember(c.id) { mutableStateOf(c.adjust) }
    var activeIdx by remember { mutableIntStateOf(0) }
    val param = ADJUST_PARAMS[activeIdx.coerceIn(0, ADJUST_PARAMS.lastIndex)]
    val curVal = param.get(adj)

    ToolPanel(
        "Adjust", close, modifier, tag = "adjust_panel",
        actions = {
            PanelAction(
                LucideIcons.CopyCheck.glyph(),
                "Apply to all",
                { ed.setAdjust(adj, merge = false, all = true) },
                tag = "adjust_apply_to_all_button",
            )
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Reset adjust",
                {
                    adj = AdjustSettings()
                    ed.setAdjust(adj, merge = false, all = false)
                },
                enabled = !adj.isIdentity,
                tag = "adjust_reset_button",
            )
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ADJUST_PARAMS.forEachIndexed { idx, p ->
                val modified = abs(p.get(adj)) >= 0.5
                val chipLabel = if (modified) "${p.label} •" else p.label
                SelectChip(
                    label = chipLabel,
                    selected = idx == activeIdx,
                    onClick = { activeIdx = idx },
                    tag = "adjust_param_${p.id}",
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        SliderRow(param.label, curVal.roundToInt().toString()) {
            val fraction = if (param.bipolar) ((curVal + 100.0) / 200.0).toFloat() else (curVal / 100.0).toFloat()
            FcSlider(
                fraction = fraction,
                onChange = { f ->
                    val raw = if (param.bipolar) (f * 200.0 - 100.0) else (f * 100.0)
                    val rounded = raw.roundToInt().toDouble()
                    adj = param.set(adj, rounded)
                    ed.setAdjust(adj, merge = true)
                },
                snapTo = if (param.bipolar) 0.5f else null,
                ticks = if (param.bipolar) listOf(0.5f) else emptyList(),
                description = param.label,
                tag = "adjust_value_slider",
            )
        }
        Spacer(Modifier.height(14.dp))
    }
}

private data class CropPreset(val id: String, val label: String, val ratio: Double?)

private val CROP_PRESETS = listOf(
    CropPreset("free", "Free", null),
    CropPreset("16_9", "16:9", 16.0 / 9.0),
    CropPreset("9_16", "9:16", 9.0 / 16.0),
    CropPreset("1_1", "1:1", 1.0),
    CropPreset("4_5", "4:5", 4.0 / 5.0),
    CropPreset("4_3", "4:3", 4.0 / 3.0),
    CropPreset("3_4", "3:4", 3.0 / 4.0),
)

@Composable
fun CropPanel(ed: EditorController, c: ClipInfo, close: () -> Unit, modifier: Modifier = Modifier) {
    var crop by remember(c.id) { mutableStateOf(c.crop) }
    val mediaW = c.mediaWidth.toDouble().let { if (it > 0) it else (ed.timeline?.width?.toDouble() ?: 1080.0) }
    val mediaH = c.mediaHeight.toDouble().let { if (it > 0) it else (ed.timeline?.height?.toDouble() ?: 1920.0) }
    val mediaAspect = (mediaW / mediaH.coerceAtLeast(1.0)).toFloat().coerceIn(0.35f, 3.0f)

    val renderer by produceState<boostlyte.vydra.core.Renderer?>(null, ed.timeline?.revision) {
        value = runCatching { ed.engine.command { renderer() } }.getOrNull()
    }
    val thumb by produceState<ImageBitmap?>(null, c.id, renderer?.revision()) {
        val r = renderer ?: return@produceState
        val sampleTime = if (c.kind == ClipKind.VIDEO) {
            c.sourceIn + ((ed.playhead - c.start).coerceIn(0L, c.duration) * c.speed).roundToLong()
        } else 0L
        value = withContext(ed.engine.thumbnails) {
            runCatching { r.thumbnail(c.item, sampleTime, 320u, null).toBitmap()?.asImageBitmap() }.getOrNull()
        }
    }

    fun applyAspectPreset(targetRatio: Double?) {
        if (targetRatio == null) return
        val curCenterX = (crop.left + crop.right) / 2.0
        val curCenterY = (crop.top + crop.bottom) / 2.0
        val normAspect = targetRatio / (mediaW / mediaH.coerceAtLeast(1.0))
        val w: Double
        val h: Double
        if (normAspect >= 1.0) {
            w = 1.0
            h = (1.0 / normAspect).coerceIn(0.08, 1.0)
        } else {
            h = 1.0
            w = normAspect.coerceIn(0.08, 1.0)
        }
        val halfW = w / 2.0
        val halfH = h / 2.0
        val l = (curCenterX - halfW).coerceIn(0.0, 1.0 - w)
        val t = (curCenterY - halfH).coerceIn(0.0, 1.0 - h)
        crop = CropRect(l, t, l + w, t + h)
        ed.setCrop(crop, merge = false)
    }

    val currentCropRatio = ((crop.right - crop.left) * mediaW) / ((crop.bottom - crop.top) * mediaH).coerceAtLeast(1.0)

    ToolPanel(
        "Crop", close, modifier, tag = "crop_panel",
        actions = {
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Reset crop",
                {
                    crop = CropRect()
                    ed.setCrop(crop, merge = false)
                },
                enabled = !crop.isFull,
                tag = "crop_reset_button",
            )
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (preset in CROP_PRESETS) {
                val isSelected = if (preset.ratio == null) crop.isFull else (!crop.isFull && abs(currentCropRatio - preset.ratio) < 0.03)
                SelectChip(
                    label = preset.label,
                    selected = isSelected,
                    onClick = { applyAspectPreset(preset.ratio) },
                    tag = "crop_preset_${preset.id}",
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .height(136.dp)
                    .aspectRatio(mediaAspect)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Fc.Raised)
                    .testTag("crop_preview_box"),
            ) {
                thumb?.let { Image(it, contentDescription = "Crop preview", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
                Canvas(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(c.id) {
                            var mode = 0 // 1=move, 2=TL, 3=TR, 4=BL, 5=BR
                            detectDragGestures(
                                onDragStart = { start ->
                                    val w = size.width.toFloat().coerceAtLeast(1f)
                                    val h = size.height.toFloat().coerceAtLeast(1f)
                                    val l = crop.left.toFloat() * w
                                    val t = crop.top.toFloat() * h
                                    val r = crop.right.toFloat() * w
                                    val b = crop.bottom.toFloat() * h
                                    val tol = 28.dp.toPx()
                                    mode = when {
                                        hypot(start.x - l, start.y - t) <= tol -> 2
                                        hypot(start.x - r, start.y - t) <= tol -> 3
                                        hypot(start.x - l, start.y - b) <= tol -> 4
                                        hypot(start.x - r, start.y - b) <= tol -> 5
                                        start.x in l..r && start.y in t..b -> 1
                                        else -> 0
                                    }
                                },
                                onDrag = { change, drag ->
                                    change.consume()
                                    if (mode == 0) return@detectDragGestures
                                    val w = size.width.toFloat().coerceAtLeast(1f)
                                    val h = size.height.toFloat().coerceAtLeast(1f)
                                    val dx = drag.x / w
                                    val dy = drag.y / h
                                    val minSpan = 0.10
                                    crop = when (mode) {
                                        1 -> {
                                            val cw = crop.right - crop.left
                                            val ch = crop.bottom - crop.top
                                            val nl = (crop.left + dx).coerceIn(0.0, 1.0 - cw)
                                            val nt = (crop.top + dy).coerceIn(0.0, 1.0 - ch)
                                            CropRect(nl, nt, nl + cw, nt + ch)
                                        }
                                        2 -> crop.copy(
                                            left = (crop.left + dx).coerceIn(0.0, crop.right - minSpan),
                                            top = (crop.top + dy).coerceIn(0.0, crop.bottom - minSpan),
                                        )
                                        3 -> crop.copy(
                                            right = (crop.right + dx).coerceIn(crop.left + minSpan, 1.0),
                                            top = (crop.top + dy).coerceIn(0.0, crop.bottom - minSpan),
                                        )
                                        4 -> crop.copy(
                                            left = (crop.left + dx).coerceIn(0.0, crop.right - minSpan),
                                            bottom = (crop.bottom + dy).coerceIn(crop.top + minSpan, 1.0),
                                        )
                                        else -> crop.copy(
                                            right = (crop.right + dx).coerceIn(crop.left + minSpan, 1.0),
                                            bottom = (crop.bottom + dy).coerceIn(crop.top + minSpan, 1.0),
                                        )
                                    }
                                    ed.setCrop(crop, merge = true)
                                },
                            )
                        },
                ) {
                    val l = crop.left.toFloat() * size.width
                    val t = crop.top.toFloat() * size.height
                    val r = crop.right.toFloat() * size.width
                    val b = crop.bottom.toFloat() * size.height
                    val scrim = Color.Black.copy(alpha = 0.58f)
                    if (t > 0f) drawRect(scrim, Offset.Zero, Size(size.width, t))
                    if (b < size.height) drawRect(scrim, Offset(0f, b), Size(size.width, size.height - b))
                    if (l > 0f) drawRect(scrim, Offset(0f, t), Size(l, b - t))
                    if (r < size.width) drawRect(scrim, Offset(r, t), Size(size.width - r, b - t))

                    // Rule-of-thirds grid lines inside crop rect
                    val gridCol = Color.White.copy(alpha = 0.35f)
                    val cw = r - l
                    val ch = b - t
                    drawLine(gridCol, Offset(l + cw / 3f, t), Offset(l + cw / 3f, b), 1.dp.toPx())
                    drawLine(gridCol, Offset(l + 2f * cw / 3f, t), Offset(l + 2f * cw / 3f, b), 1.dp.toPx())
                    drawLine(gridCol, Offset(l, t + ch / 3f), Offset(r, t + ch / 3f), 1.dp.toPx())
                    drawLine(gridCol, Offset(l, t + 2f * ch / 3f), Offset(r, t + 2f * ch / 3f), 1.dp.toPx())

                    drawRect(Color.White, Offset(l, t), Size(cw, ch), style = Stroke(2.dp.toPx()))
                    val hr = 5.dp.toPx()
                    for (pt in listOf(Offset(l, t), Offset(r, t), Offset(l, b), Offset(r, b))) {
                        drawCircle(Fc.Accent, hr, pt)
                        drawCircle(Color.White, hr, pt, style = Stroke(1.5.dp.toPx()))
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "Drag corners to crop or drag inside to reposition",
            style = FcType.Caption,
            color = Fc.Detail,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 12.dp),
        )
    }
}

private fun hypot(dx: Float, dy: Float): Float = kotlin.math.sqrt(dx * dx + dy * dy)

private val CANVAS_COLORS: List<Pair<String, UInt>> = listOf(
    "black" to 0xFF000000u,
    "charcoal" to 0xFF1C1C1Eu,
    "slate" to 0xFF334155u,
    "white" to 0xFFFFFFFFu,
    "cream" to 0xFFF5EFE6u,
    "crimson" to 0xFF991B1Bu,
    "coral" to 0xFFE11D48u,
    "amber" to 0xFFD97706u,
    "forest" to 0xFF14532Du,
    "teal" to 0xFF0F766Eu,
    "navy" to 0xFF1E3A8Au,
    "indigo" to 0xFF4338CAu,
    "plum" to 0xFF701A75u,
)

private val CANVAS_GRADIENTS: List<Triple<String, UInt, UInt>> = listOf(
    Triple("Midnight", 0xFF0F172Au, 0xFF312E81u),
    Triple("Sunset", 0xFF9A3412u, 0xFFBE185Du),
    Triple("Ocean", 0xFF0C4A6Eu, 0xFF0F766Eu),
    Triple("Aurora", 0xFF064E3Bu, 0xFF1E3A8Au),
    Triple("Rose", 0xFF881337u, 0xFF4C1D95u),
    Triple("Obsidian", 0xFF09090Bu, 0xFF27272Au),
    Triple("Warm sand", 0xFFD97706u, 0xFF78350Fu),
    Triple("Neon", 0xFF4338CAu, 0xFFDB2777u),
)

@Composable
fun CanvasPanel(ed: EditorController, close: () -> Unit, modifier: Modifier = Modifier) {
    val t = ed.timeline ?: return
    var bg by remember(t.canvasBg) { mutableStateOf(t.canvasBg) }

    ToolPanel(
        "Canvas", close, modifier, tag = "canvas_panel",
        actions = {
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Reset canvas",
                {
                    bg = CanvasBgSettings()
                    ed.setCanvasBg(bg, merge = false)
                },
                enabled = bg.mode != CanvasBgMode.BLACK,
                tag = "canvas_reset_button",
            )
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                CanvasBgMode.BLACK to "Black",
                CanvasBgMode.BLUR to "Blur",
                CanvasBgMode.COLOR to "Color",
                CanvasBgMode.GRADIENT to "Gradient",
            ).forEach { (mode, label) ->
                SelectChip(
                    label = label,
                    selected = bg.mode == mode,
                    onClick = {
                        bg = when (mode) {
                            CanvasBgMode.BLACK -> CanvasBgSettings(CanvasBgMode.BLACK)
                            CanvasBgMode.BLUR -> bg.copy(mode = CanvasBgMode.BLUR)
                            CanvasBgMode.COLOR -> bg.copy(
                                mode = CanvasBgMode.COLOR,
                                color = if (bg.color == 0xFF000000u) 0xFF1E3A8Au else bg.color,
                            )
                            CanvasBgMode.GRADIENT -> bg.copy(
                                mode = CanvasBgMode.GRADIENT,
                                color = if (bg.color == 0xFF000000u) 0xFF0F172Au else bg.color,
                                color2 = if (bg.color2 == 0xFF1A1A2Eu) 0xFF312E81u else bg.color2,
                            )
                        }
                        ed.setCanvasBg(bg, merge = false)
                    },
                    tag = "canvas_mode_${mode.name.lowercase()}",
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        when (bg.mode) {
            CanvasBgMode.BLACK -> {
                Text(
                    "Standard black background behind non-filling clips.",
                    style = FcType.Caption,
                    color = Fc.Detail,
                    modifier = Modifier.padding(horizontal = FcSize.PanelPadding, vertical = 10.dp),
                )
            }
            CanvasBgMode.BLUR -> {
                SliderRow("Blur amount", "${(bg.blur * 100).roundToInt()}%") {
                    FcSlider(
                        fraction = ((bg.blur - 0.05) / 0.95).toFloat().coerceIn(0f, 1f),
                        onChange = { f ->
                            bg = bg.copy(mode = CanvasBgMode.BLUR, blur = 0.05 + f * 0.95)
                            ed.setCanvasBg(bg, merge = true)
                        },
                        description = "Blur amount",
                        tag = "canvas_blur_slider",
                    )
                }
                Spacer(Modifier.height(12.dp))
            }
            CanvasBgMode.COLOR -> {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = FcSize.PanelPadding, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    for ((name, col) in CANVAS_COLORS) {
                        val selected = bg.color == col
                        Box(
                            Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Color(col.toInt()))
                                .border(
                                    width = if (selected) 3.dp else 1.dp,
                                    color = if (selected) Color.White else Fc.Divider,
                                    shape = CircleShape,
                                )
                                .clickable(role = Role.RadioButton) {
                                    bg = bg.copy(mode = CanvasBgMode.COLOR, color = col)
                                    ed.setCanvasBg(bg, merge = false)
                                }
                                .testTag("canvas_color_$name")
                                .semantics {
                                    contentDescription = "Canvas color $name"
                                    this.selected = selected
                                },
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            CanvasBgMode.GRADIENT -> {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = FcSize.PanelPadding, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    for ((label, c1, c2) in CANVAS_GRADIENTS) {
                        val selected = bg.color == c1 && bg.color2 == c2
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(
                                Modifier
                                    .size(52.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Brush.linearGradient(listOf(Color(c1.toInt()), Color(c2.toInt()))))
                                    .border(
                                        width = if (selected) 2.5.dp else 1.dp,
                                        color = if (selected) Color.White else Fc.Divider,
                                        shape = RoundedCornerShape(14.dp),
                                    )
                                    .clickable(role = Role.RadioButton) {
                                        bg = bg.copy(mode = CanvasBgMode.GRADIENT, color = c1, color2 = c2)
                                        ed.setCanvasBg(bg, merge = false)
                                    }
                                    .testTag("canvas_gradient_${label.lowercase().replace(' ', '_')}")
                                    .semantics {
                                        contentDescription = "$label gradient"
                                        this.selected = selected
                                    },
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(label, style = FcType.Caption, color = if (selected) Fc.Title else Fc.Detail)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
fun AnimationPanel(ed: EditorController, c: ClipInfo, close: () -> Unit, modifier: Modifier = Modifier) {
    val presets = remember { clipAnimationPresets() }
    var isInTab by remember { mutableStateOf(true) }
    val currentId = if (isInTab) c.animIn else c.animOut
    val rawDur = if (isInTab) c.animInDuration else c.animOutDuration
    val maxDurSec = (min(3.0, c.duration.toDouble() / TPS)).coerceAtLeast(0.1)
    var durSec by remember(c.id, isInTab, currentId) {
        mutableDoubleStateOf((rawDur.toDouble() / TPS).coerceIn(0.1, maxDurSec))
    }

    ToolPanel(
        "Animation", close, modifier, tag = "animation_panel",
        actions = {
            PanelAction(
                LucideIcons.CopyCheck.glyph(),
                "Apply to all",
                { ed.setClipAnimation(isInTab, currentId, (durSec * TPS).roundToLong(), merge = false, all = true) },
                tag = "animation_apply_to_all_button",
            )
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Clear animation",
                { ed.setClipAnimation(isInTab, "", (0.5 * TPS).toLong(), merge = false, all = false) },
                enabled = currentId.isNotEmpty(),
                tag = "animation_reset_button",
            )
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val inName = PresetsCatalog.findClipAnimation(c.animIn)?.name
            val outName = PresetsCatalog.findClipAnimation(c.animOut)?.name
            SelectChip(
                label = if (inName != null) "In • $inName" else "In",
                selected = isInTab,
                onClick = { isInTab = true },
                tag = "animation_tab_in",
            )
            SelectChip(
                label = if (outName != null) "Out • $outName" else "Out",
                selected = !isInTab,
                onClick = { isInTab = false },
                tag = "animation_tab_out",
            )
        }
        Spacer(Modifier.height(8.dp))
        LazyVerticalGrid(
            columns = GridCells.Adaptive(84.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = if (currentId.isEmpty()) 232.dp else 156.dp)
                .padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                PresetTile(
                    name = "None",
                    selected = currentId.isEmpty(),
                    onClick = { ed.setClipAnimation(isInTab, "", (0.5 * TPS).toLong(), merge = false) },
                    tag = "animation_item_none",
                ) {
                    GlyphIcon(LucideIcons.Ban.glyph(), Fc.Body, size = 28.dp)
                }
            }
            items(presets, key = { it.id }) { p ->
                val active = currentId == p.id
                PresetTile(
                    name = p.name,
                    selected = active,
                    onClick = { ed.setClipAnimation(isInTab, p.id, (durSec * TPS).roundToLong(), merge = false) },
                    tag = "animation_item_${p.id}",
                ) {
                    AnimationGlyph(p.id, if (active) Fc.AccentLight else Fc.Icon)
                }
            }
        }
        if (currentId.isNotEmpty()) {
            HorizontalDivider(color = Fc.Divider, thickness = 1.dp)
            Spacer(Modifier.height(10.dp))
            SliderRow("Duration", "%.1fs".format(durSec)) {
                val span = (maxDurSec - 0.1).coerceAtLeast(0.01)
                FcSlider(
                    fraction = ((durSec - 0.1) / span).toFloat().coerceIn(0f, 1f),
                    onChange = { f ->
                        durSec = ((0.1 + f * span) * 10.0).roundToInt() / 10.0
                        ed.setClipAnimation(isInTab, currentId, (durSec * TPS).roundToLong(), merge = true)
                    },
                    description = "Animation duration",
                    tag = "animation_duration_slider",
                )
            }
            Spacer(Modifier.height(10.dp))
        } else {
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun AnimationGlyph(id: String, tint: Color) {
    val icon = when (id) {
        "fade" -> LucideIcons.Blend
        "slide_left" -> LucideIcons.ChevronLeft
        "slide_right" -> LucideIcons.ChevronRight
        "slide_up" -> LucideIcons.ChevronUp
        "slide_down" -> LucideIcons.ChevronDown
        "zoom_in" -> LucideIcons.Maximize
        "zoom_out" -> LucideIcons.Minimize
        "spin" -> LucideIcons.RefreshCw
        else -> LucideIcons.Sparkles
    }
    GlyphIcon(icon.glyph(), tint, size = 28.dp)
}

private val DENOISE_LEVELS = listOf(
    "off" to ("Off" to 0.0),
    "light" to ("Light" to 0.35),
    "medium" to ("Medium" to 0.65),
    "strong" to ("Strong" to 0.95),
)

@Composable
fun DenoisePanel(ed: EditorController, c: ClipInfo, close: () -> Unit, modifier: Modifier = Modifier) {
    var amt by remember(c.id) { mutableDoubleStateOf(c.denoise) }
    ToolPanel(
        "Reduce noise", close, modifier, tag = "denoise_panel",
        actions = {
            PanelAction(
                LucideIcons.CopyCheck.glyph(),
                "Apply to all",
                { ed.setDenoise(amt, merge = false, all = true) },
                tag = "denoise_apply_to_all_button",
            )
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Reset noise reduction",
                {
                    amt = 0.0
                    ed.setDenoise(0.0, merge = false, all = false)
                },
                enabled = amt > 0.005,
                tag = "denoise_reset_button",
            )
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((id, pair) in DENOISE_LEVELS) {
                val (label, v) = pair
                SelectChip(
                    label = label,
                    selected = abs(amt - v) < 0.04,
                    onClick = {
                        amt = v
                        ed.setDenoise(v, merge = false)
                    },
                    tag = "denoise_preset_$id",
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        SliderRow("Strength", "${(amt * 100).roundToInt()}%") {
            FcSlider(
                fraction = amt.toFloat().coerceIn(0f, 1f),
                onChange = { f ->
                    amt = (f * 100).roundToInt() / 100.0
                    ed.setDenoise(amt, merge = true)
                },
                description = "Noise reduction strength",
                tag = "denoise_strength_slider",
            )
        }
        Text(
            "Suppresses background hum, hiss, and room noise during playback and export.",
            style = FcType.Caption,
            color = Fc.Detail,
            modifier = Modifier.padding(horizontal = FcSize.PanelPadding, vertical = 8.dp),
        )
        Spacer(Modifier.height(8.dp))
    }
}
