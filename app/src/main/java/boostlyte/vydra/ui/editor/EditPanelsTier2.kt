package boostlyte.vydra.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import boostlyte.vydra.core.BlendModeKind
import boostlyte.vydra.core.ChromaKeySettings
import boostlyte.vydra.core.ClipInfo
import boostlyte.vydra.core.ClipKind
import boostlyte.vydra.core.MaskSettings
import boostlyte.vydra.core.MaskShape
import boostlyte.vydra.core.Placement
import boostlyte.vydra.core.SpeedCurveMath
import boostlyte.vydra.core.SpeedCurvePoint
import boostlyte.vydra.core.TPS
import boostlyte.vydra.core.TimelineEdits
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcSize
import boostlyte.vydra.ui.FcSlider
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.Inter
import boostlyte.vydra.ui.Glyphs
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.PanelAction
import boostlyte.vydra.ui.SelectChip
import boostlyte.vydra.ui.SliderLook
import boostlyte.vydra.ui.SliderRow
import boostlyte.vydra.ui.ToolPanel
import boostlyte.vydra.ui.glyph
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@Composable
fun KeyframesPanel(ed: EditorController, c: ClipInfo, close: () -> Unit, modifier: Modifier = Modifier) {
    val rel = (ed.playhead - c.start).coerceIn(0L, c.duration)
    val tol = maxOf(ed.frameTicks * 2, (TPS * 0.08).toLong())
    val hasKfAtPlayhead = c.visualKeyframes.any { abs(it.timeOffsetTicks - rel) <= tol }
    val insideClip = ed.playhead >= c.start && ed.playhead <= c.start + c.duration

    val currentPlacement by produceState<Placement?>(null, c.id, ed.playhead, c.visualKeyframes.size, ed.timeline?.revision) {
        value = ed.placementOf(c.id)
    }
    val effOpacity = TimelineEdits.effectiveVisualOpacityAt(c.opacity, c.visualKeyframes, rel)

    var scaleVal by remember(c.id, ed.playhead, c.visualKeyframes.size, currentPlacement?.scale) {
        mutableDoubleStateOf((currentPlacement?.scale ?: 1.0).coerceIn(0.2, 4.0))
    }
    var rotVal by remember(c.id, ed.playhead, c.visualKeyframes.size, currentPlacement?.rotation) {
        mutableDoubleStateOf((currentPlacement?.rotation ?: 0.0).coerceIn(-180.0, 180.0))
    }
    var opVal by remember(c.id, ed.playhead, c.visualKeyframes.size, effOpacity) {
        mutableDoubleStateOf(effOpacity)
    }

    fun pushTransform(newScale: Double, newRot: Double, merge: Boolean) {
        val pl = currentPlacement ?: return
        ed.setPlacement(
            c.id,
            pl.copy(scale = newScale.coerceIn(0.2, 4.0), rotation = newRot.coerceIn(-180.0, 180.0)),
            merge = merge,
        )
    }

    ToolPanel(
        "Keyframe",
        close,
        modifier,
        tag = "keyframes_panel",
        actions = {
            if (c.visualKeyframes.isNotEmpty()) {
                PanelAction(LucideIcons.ChevronLeft.glyph(), "Previous keyframe", { ed.jumpVisualKeyframe(next = false) }, tag = "visual_kf_prev_button")
                PanelAction(LucideIcons.ChevronRight.glyph(), "Next keyframe", { ed.jumpVisualKeyframe(next = true) }, tag = "visual_kf_next_button")
            }
            PanelAction(
                Glyphs.keyframe(filled = hasKfAtPlayhead),
                if (hasKfAtPlayhead) "Remove keyframe" else "Add keyframe",
                { ed.toggleVisualKeyframe() },
                enabled = insideClip,
                tag = "visual_kf_toggle_button",
            )
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Clear keyframes",
                { ed.clearVisualKeyframes() },
                enabled = c.visualKeyframes.isNotEmpty(),
                tag = "visual_kf_reset_button",
            )
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val count = c.visualKeyframes.size
            Text(
                if (count == 0) {
                    "Tap the diamond to add a keyframe at ${TimelineMath.clock(rel)}"
                } else {
                    "$count keyframe${if (count == 1) "" else "s"} • at ${TimelineMath.clock(rel)}"
                },
                style = FcType.Caption,
                color = Fc.Secondary,
            )
            if (count > 0) {
                SelectChip("Clear all", selected = false, onClick = { ed.clearVisualKeyframes() }, tag = "visual_kf_clear_all_chip")
            }
        }
        Spacer(Modifier.height(6.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 220.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            SliderRow("Scale", "%.2f×".format(scaleVal)) {
                FcSlider(
                    fraction = ((scaleVal - 0.2) / 3.8).toFloat().coerceIn(0f, 1f),
                    onChange = { f ->
                        scaleVal = ((0.2 + f * 3.8) * 100.0).roundToInt() / 100.0
                        pushTransform(scaleVal, rotVal, merge = true)
                    },
                    snapTo = (0.8f / 3.8f),
                    description = "Scale",
                    tag = "visual_kf_scale_slider",
                )
            }
            Spacer(Modifier.height(6.dp))
            SliderRow("Rotation", "${rotVal.roundToInt()}°") {
                FcSlider(
                    fraction = ((rotVal + 180.0) / 360.0).toFloat().coerceIn(0f, 1f),
                    onChange = { f ->
                        rotVal = (f * 360.0 - 180.0).roundToInt().toDouble()
                        pushTransform(scaleVal, rotVal, merge = true)
                    },
                    snapTo = 0.5f,
                    ticks = listOf(0.5f),
                    description = "Rotation",
                    tag = "visual_kf_rotation_slider",
                )
            }
            Spacer(Modifier.height(6.dp))
            SliderRow("Opacity", "${(opVal * 100).roundToInt()}%") {
                FcSlider(
                    fraction = opVal.toFloat().coerceIn(0f, 1f),
                    onChange = { f ->
                        opVal = (f * 100.0).roundToInt() / 100.0
                        ed.setOpacity(opVal)
                    },
                    look = SliderLook.Opacity,
                    description = "Opacity",
                    tag = "visual_kf_opacity_slider",
                )
            }
            Text(
                "Drag or pinch on the preview to animate position, scale, and rotation between keyframes.",
                style = FcType.Caption,
                color = Fc.Detail,
                modifier = Modifier.padding(horizontal = FcSize.PanelPadding, vertical = 10.dp),
            )
        }
    }
}

private fun speedToGraphFraction(speed: Double): Float {
    val s = speed.coerceIn(SpeedCurveMath.MIN_SPEED, SpeedCurveMath.MAX_SPEED)
    return if (s <= 1.0) {
        ((s - SpeedCurveMath.MIN_SPEED) / (1.0 - SpeedCurveMath.MIN_SPEED) * 0.45).toFloat()
    } else {
        (0.45 + (s - 1.0) / (SpeedCurveMath.MAX_SPEED - 1.0) * 0.55).toFloat()
    }
}

private fun graphFractionToSpeed(frac: Float): Double {
    val f = frac.coerceIn(0f, 1f).toDouble()
    val raw = if (f <= 0.45) {
        SpeedCurveMath.MIN_SPEED + (f / 0.45) * (1.0 - SpeedCurveMath.MIN_SPEED)
    } else {
        1.0 + ((f - 0.45) / 0.55) * (SpeedCurveMath.MAX_SPEED - 1.0)
    }
    return (raw * 20.0).roundToInt() / 20.0
}

private fun curveMatchesPreset(curve: List<SpeedCurvePoint>, preset: List<SpeedCurvePoint>): Boolean {
    if (curve.size < 2 && preset.size == 2 && preset.all { abs(it.speed - 1.0) < 0.02 }) return true
    if (curve.size != preset.size) return false
    return curve.indices.all { i ->
        abs(curve[i].pos - preset[i].pos) < 0.03 && abs(curve[i].speed - preset[i].speed) < 0.06
    }
}

@Composable
fun SpeedCurvePanel(ed: EditorController, c: ClipInfo, close: () -> Unit, modifier: Modifier = Modifier) {
    val initialPoints = remember(c.id, c.speedCurve) {
        if (c.speedCurve.size >= 2) SpeedCurveMath.normalize(c.speedCurve) else SpeedCurveMath.PRESETS.first().points
    }
    var points by remember(c.id, c.speedCurve) { mutableStateOf(initialPoints) }
    var selectedIdx by remember(c.id) { mutableIntStateOf(-1) }
    val measurer = rememberTextMeasurer()

    val sourceSpan = remember(c.id, c.duration, c.speed, c.speedCurve) {
        SpeedCurveMath.sourceSpanTicksForClip(c.duration, c.speed, c.speedCurve)
    }
    val previewDur = remember(points, sourceSpan) {
        val isNormal = curveMatchesPreset(points, SpeedCurveMath.PRESETS.first().points)
        if (isNormal) SpeedCurveMath.durationTicksForSourceSpan(sourceSpan, 1.0, emptyList())
        else SpeedCurveMath.durationTicksForSourceSpan(sourceSpan, 1.0, points)
    }
    val rel = (ed.playhead - c.start).coerceIn(0L, c.duration)
    val playheadU = remember(rel, c.duration, points) {
        SpeedCurveMath.sourceProgressAtTimelineTick(rel, c.duration, points).toFloat()
    }

    fun commitCurve(newPoints: List<SpeedCurvePoint>, done: Boolean) {
        val clean = SpeedCurveMath.normalize(newPoints)
        points = clean
        val isFlatNormal = clean.size == 2 && abs(clean[0].speed - 1.0) < 0.02 && abs(clean[1].speed - 1.0) < 0.02
        ed.setSpeedCurve(if (isFlatNormal) emptyList() else clean, done = done)
    }

    ToolPanel(
        "Curve",
        close,
        modifier,
        tag = "speed_curve_panel",
        actions = {
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Reset speed curve",
                {
                    selectedIdx = -1
                    points = SpeedCurveMath.PRESETS.first().points
                    ed.setSpeedCurve(emptyList(), done = true)
                },
                enabled = c.speedCurve.size >= 2,
                tag = "speed_curve_reset_button",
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
            for (preset in SpeedCurveMath.PRESETS) {
                val active = curveMatchesPreset(points, preset.points)
                SelectChip(
                    label = preset.name,
                    selected = active,
                    onClick = {
                        selectedIdx = -1
                        if (preset.id == "normal") {
                            points = preset.points
                            ed.setSpeedCurve(emptyList(), done = true)
                        } else {
                            commitCurve(preset.points, done = true)
                        }
                    },
                    tag = "speed_curve_preset_${preset.id}",
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = FcSize.PanelPadding)
                .height(142.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Fc.Raised)
                .border(1.dp, Fc.Divider, RoundedCornerShape(12.dp)),
        ) {
            Canvas(
                Modifier
                    .fillMaxSize()
                    .testTag("speed_curve_graph")
                    .pointerInput(c.id) {
                        val padX = 18.dp.toPx()
                        val padY = 16.dp.toPx()
                        val hitRadius = 26.dp.toPx()
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val gw = (size.width - padX * 2f).coerceAtLeast(1f)
                            val gh = (size.height - padY * 2f).coerceAtLeast(1f)

                            var hit = -1
                            var bestDist = hitRadius
                            points.forEachIndexed { idx, pt ->
                                val px = padX + pt.pos.toFloat() * gw
                                val py = padY + (1f - speedToGraphFraction(pt.speed)) * gh
                                val d = hypot(down.position.x - px, down.position.y - py)
                                if (d < bestDist) {
                                    bestDist = d
                                    hit = idx
                                }
                            }

                            if (hit >= 0) {
                                selectedIdx = hit
                                var curList = points.toMutableList()
                                var moved = false
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ch.pressed) break
                                    moved = true
                                    ch.consume()
                                    val nx = ((ch.position.x - padX) / gw).coerceIn(0f, 1f).toDouble()
                                    val ny = (1f - ((ch.position.y - padY) / gh).coerceIn(0f, 1f))
                                    val newSpeed = graphFractionToSpeed(ny)
                                    val newPos = when (hit) {
                                        0 -> 0.0
                                        curList.lastIndex -> 1.0
                                        else -> {
                                            val lo = (curList[hit - 1].pos + 0.03).coerceAtMost(0.95)
                                            val hi = (curList[hit + 1].pos - 0.03).coerceAtLeast(lo)
                                            nx.coerceIn(lo, hi)
                                        }
                                    }
                                    curList[hit] = SpeedCurvePoint(newPos, newSpeed)
                                    commitCurve(curList, done = false)
                                }
                                if (moved) {
                                    commitCurve(points, done = true)
                                }
                            } else {
                                // Wait for release to check if tap (add point)
                                var dragged = false
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ch.pressed) break
                                    if ((ch.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                        dragged = true
                                    }
                                }
                                if (!dragged && points.size < 10) {
                                    val u = ((down.position.x - padX) / gw).coerceIn(0.04f, 0.96f).toDouble()
                                    val yFrac = (1f - ((down.position.y - padY) / gh).coerceIn(0f, 1f))
                                    val spd = graphFractionToSpeed(yFrac)
                                    if (points.none { abs(it.pos - u) < 0.03 }) {
                                        val next = (points + SpeedCurvePoint(u, spd)).sortedBy { it.pos }
                                        commitCurve(next, done = true)
                                        selectedIdx = points.indexOfFirst { abs(it.pos - u) < 0.03 }
                                    }
                                }
                            }
                        }
                    },
            ) {
                val padX = 18.dp.toPx()
                val padY = 16.dp.toPx()
                val gw = (size.width - padX * 2f).coerceAtLeast(1f)
                val gh = (size.height - padY * 2f).coerceAtLeast(1f)

                val y1x = padY + (1f - speedToGraphFraction(1.0)) * gh
                drawLine(
                    color = Fc.Detail.copy(alpha = 0.45f),
                    start = Offset(padX, y1x),
                    end = Offset(padX + gw, y1x),
                    strokeWidth = 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f)),
                )
                val labelStyle = TextStyle(fontFamily = Inter, fontSize = 10.sp, color = Fc.Detail)
                drawText(measurer.measure("8×", labelStyle), topLeft = Offset(4.dp.toPx(), padY - 6.dp.toPx()))
                drawText(measurer.measure("1×", labelStyle), topLeft = Offset(4.dp.toPx(), y1x - 7.dp.toPx()))
                drawText(measurer.measure("0.1×", labelStyle), topLeft = Offset(2.dp.toPx(), padY + gh - 7.dp.toPx()))

                // Playhead vertical line
                val pxHead = padX + playheadU * gw
                drawLine(
                    color = Color.White.copy(alpha = 0.5f),
                    start = Offset(pxHead, padY),
                    end = Offset(pxHead, padY + gh),
                    strokeWidth = 1.dp.toPx(),
                )

                val screenPts = points.map { pt ->
                    Offset(
                        padX + pt.pos.toFloat() * gw,
                        padY + (1f - speedToGraphFraction(pt.speed)) * gh,
                    )
                }
                if (screenPts.size >= 2) {
                    val fillPath = Path().apply {
                        moveTo(screenPts.first().x, padY + gh)
                        for (pt in screenPts) lineTo(pt.x, pt.y)
                        lineTo(screenPts.last().x, padY + gh)
                        close()
                    }
                    drawPath(
                        fillPath,
                        Brush.verticalGradient(
                            colors = listOf(Fc.Accent.copy(alpha = 0.30f), Color.Transparent),
                            startY = padY,
                            endY = padY + gh,
                        ),
                    )
                    val linePath = Path().apply {
                        moveTo(screenPts.first().x, screenPts.first().y)
                        for (pt in screenPts.drop(1)) lineTo(pt.x, pt.y)
                    }
                    drawPath(
                        linePath,
                        Fc.AccentLight,
                        style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                }

                screenPts.forEachIndexed { idx, pt ->
                    val isSel = idx == selectedIdx
                    if (isSel) {
                        drawCircle(Fc.Accent.copy(alpha = 0.35f), 11.dp.toPx(), pt)
                    }
                    drawCircle(Fc.Accent, if (isSel) 6.5.dp.toPx() else 5.dp.toPx(), pt)
                    drawCircle(Color.White, if (isSel) 6.5.dp.toPx() else 5.dp.toPx(), pt, style = Stroke(1.8.dp.toPx()))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Duration: ${TimelineMath.clock(previewDur)} ${TimelineMath.frameOfSecond(previewDur, ed.rateNum, ed.rateDen)}",
                style = FcType.Caption,
                color = Fc.Secondary,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val canAdd = points.size < 10 && points.none { abs(it.pos - playheadU) < 0.03 } && playheadU in 0.03f..0.97f
                SelectChip(
                    label = "+ Beat",
                    selected = false,
                    onClick = {
                        if (canAdd) {
                            val spd = SpeedCurveMath.speedAtSourceProgress(playheadU.toDouble(), points)
                            val next = (points + SpeedCurvePoint(playheadU.toDouble(), spd)).sortedBy { it.pos }
                            commitCurve(next, done = true)
                            selectedIdx = points.indexOfFirst { abs(it.pos - playheadU) < 0.03 }
                        }
                    },
                    tag = "speed_curve_add_point",
                )
                if (selectedIdx in 1 until points.lastIndex) {
                    SelectChip(
                        label = "Remove",
                        selected = false,
                        onClick = {
                            val next = points.toMutableList().apply { removeAt(selectedIdx) }
                            selectedIdx = -1
                            commitCurve(next, done = true)
                        },
                        tag = "speed_curve_remove_point",
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}

private val MASK_SHAPES = listOf(
    MaskShape.NONE to "None",
    MaskShape.LINEAR to "Split",
    MaskShape.MIRROR to "Mirror",
    MaskShape.CIRCLE to "Circle",
    MaskShape.RECTANGLE to "Rectangle",
    MaskShape.HEART to "Heart",
    MaskShape.STAR to "Star",
)

@Composable
fun MaskPanel(ed: EditorController, c: ClipInfo, close: () -> Unit, modifier: Modifier = Modifier) {
    var mask by remember(c.id, c.mask.shape) { mutableStateOf(c.mask) }

    fun update(next: MaskSettings, merge: Boolean) {
        mask = next
        ed.setMask(next, merge = merge)
    }

    ToolPanel(
        "Mask",
        close,
        modifier,
        tag = "mask_panel",
        actions = {
            PanelAction(
                LucideIcons.CopyCheck.glyph(),
                "Apply to all",
                { ed.setMask(mask, merge = false, all = true) },
                tag = "mask_apply_to_all_button",
            )
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Reset mask",
                { update(MaskSettings(), merge = false) },
                enabled = mask.shape != MaskShape.NONE,
                tag = "mask_reset_button",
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
            for ((shape, label) in MASK_SHAPES) {
                SelectChip(
                    label = label,
                    selected = mask.shape == shape,
                    onClick = {
                        val next = if (shape == MaskShape.NONE) MaskSettings() else mask.copy(shape = shape)
                        update(next, merge = false)
                    },
                    tag = "mask_shape_${shape.name.lowercase()}",
                )
            }
        }
        if (mask.shape == MaskShape.NONE) {
            Text(
                "Choose a shape to cut or reveal parts of the clip.",
                style = FcType.Caption,
                color = Fc.Detail,
                modifier = Modifier.padding(horizontal = FcSize.PanelPadding, vertical = 14.dp),
            )
        } else {
            Spacer(Modifier.height(6.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 228.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Mask shape controls", style = FcType.Caption, color = Fc.Secondary)
                    SelectChip(
                        label = if (mask.invert) "Inverted" else "Invert",
                        selected = mask.invert,
                        onClick = { update(mask.copy(invert = !mask.invert), merge = false) },
                        tag = "mask_invert_chip",
                    )
                }
                Spacer(Modifier.height(4.dp))
                SliderRow("Feather", "${(mask.feather * 100).roundToInt()}%") {
                    FcSlider(
                        fraction = mask.feather.toFloat().coerceIn(0f, 1f),
                        onChange = { f -> update(mask.copy(feather = (f * 100).roundToInt() / 100.0), merge = true) },
                        description = "Feather",
                        tag = "mask_feather_slider",
                    )
                }
                if (mask.shape != MaskShape.LINEAR) {
                    Spacer(Modifier.height(4.dp))
                    SliderRow("Width", "${(mask.scaleX * 100).roundToInt()}%") {
                        FcSlider(
                            fraction = ((mask.scaleX - 0.1) / 1.4).toFloat().coerceIn(0f, 1f),
                            onChange = { f ->
                                val sx = ((0.1 + f * 1.4) * 100).roundToInt() / 100.0
                                update(mask.copy(scaleX = sx), merge = true)
                            },
                            description = "Mask width",
                            tag = "mask_width_slider",
                        )
                    }
                    if (mask.shape != MaskShape.MIRROR) {
                        Spacer(Modifier.height(4.dp))
                        SliderRow("Height", "${(mask.scaleY * 100).roundToInt()}%") {
                            FcSlider(
                                fraction = ((mask.scaleY - 0.1) / 1.4).toFloat().coerceIn(0f, 1f),
                                onChange = { f ->
                                    val sy = ((0.1 + f * 1.4) * 100).roundToInt() / 100.0
                                    update(mask.copy(scaleY = sy), merge = true)
                                },
                                description = "Mask height",
                                tag = "mask_height_slider",
                            )
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                SliderRow("Rotation", "${mask.rotation.roundToInt()}°") {
                    FcSlider(
                        fraction = ((mask.rotation + 180.0) / 360.0).toFloat().coerceIn(0f, 1f),
                        onChange = { f -> update(mask.copy(rotation = (f * 360.0 - 180.0).roundToInt().toDouble()), merge = true) },
                        snapTo = 0.5f,
                        ticks = listOf(0.5f),
                        description = "Mask rotation",
                        tag = "mask_rotation_slider",
                    )
                }
                Spacer(Modifier.height(4.dp))
                SliderRow("Center X", "${(mask.centerX * 100).roundToInt()}%") {
                    FcSlider(
                        fraction = mask.centerX.toFloat().coerceIn(0f, 1f),
                        onChange = { f -> update(mask.copy(centerX = (f * 100).roundToInt() / 100.0), merge = true) },
                        snapTo = 0.5f,
                        description = "Mask horizontal position",
                        tag = "mask_cx_slider",
                    )
                }
                Spacer(Modifier.height(4.dp))
                SliderRow("Center Y", "${(mask.centerY * 100).roundToInt()}%") {
                    FcSlider(
                        fraction = mask.centerY.toFloat().coerceIn(0f, 1f),
                        onChange = { f -> update(mask.copy(centerY = (f * 100).roundToInt() / 100.0), merge = true) },
                        snapTo = 0.5f,
                        description = "Mask vertical position",
                        tag = "mask_cy_slider",
                    )
                }
                if (mask.shape == MaskShape.RECTANGLE) {
                    Spacer(Modifier.height(4.dp))
                    SliderRow("Corner", "${(mask.cornerRadius * 100).roundToInt()}%") {
                        FcSlider(
                            fraction = mask.cornerRadius.toFloat().coerceIn(0f, 1f),
                            onChange = { f -> update(mask.copy(cornerRadius = (f * 100).roundToInt() / 100.0), merge = true) },
                            description = "Corner radius",
                            tag = "mask_corner_slider",
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

private val BLEND_MODES = listOf(
    BlendModeKind.NORMAL to "Normal",
    BlendModeKind.MULTIPLY to "Multiply",
    BlendModeKind.SCREEN to "Screen",
    BlendModeKind.OVERLAY to "Overlay",
    BlendModeKind.DARKEN to "Darken",
    BlendModeKind.LIGHTEN to "Lighten",
    BlendModeKind.ADD to "Add",
    BlendModeKind.SOFT_LIGHT to "Soft light",
)

@Composable
fun BlendPanel(ed: EditorController, c: ClipInfo, close: () -> Unit, modifier: Modifier = Modifier) {
    val rel = (ed.playhead - c.start).coerceIn(0L, c.duration)
    val effOp = TimelineEdits.effectiveVisualOpacityAt(c.opacity, c.visualKeyframes, rel)
    var opacity by remember(c.id, ed.playhead, c.visualKeyframes.size, effOp) { mutableDoubleStateOf(effOp) }

    ToolPanel(
        "Blend",
        close,
        modifier,
        tag = "blend_panel",
        actions = {
            PanelAction(
                LucideIcons.CopyCheck.glyph(),
                "Apply to all",
                { ed.setBlendMode(c.blendMode, all = true) },
                tag = "blend_apply_to_all_button",
            )
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Reset blend",
                { ed.setBlendMode(BlendModeKind.NORMAL) },
                enabled = c.blendMode != BlendModeKind.NORMAL,
                tag = "blend_reset_button",
            )
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = FcSize.PanelPadding, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((mode, label) in BLEND_MODES) {
                SelectChip(
                    label = label,
                    selected = c.blendMode == mode,
                    onClick = { ed.setBlendMode(mode) },
                    tag = "blend_mode_${mode.name.lowercase()}",
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = Fc.Divider, thickness = 1.dp)
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = FcSize.PanelPadding - 10.dp, end = FcSize.PanelPadding, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FcSlider(
                fraction = opacity.toFloat().coerceIn(0f, 1f),
                onChange = { f ->
                    opacity = (f * 100.0).roundToInt() / 100.0
                    ed.setOpacity(opacity)
                },
                look = SliderLook.Opacity,
                description = "Blend opacity",
                tag = "blend_opacity_slider",
                modifier = Modifier.weight(1f),
            )
            Text(
                "${(opacity * 100).roundToInt()}%",
                style = FcType.Value,
                color = Fc.Secondary,
                modifier = Modifier.width(56.dp),
            )
        }
    }
}

private val CHROMA_PRESET_COLORS = listOf(
    "green" to ("Green" to 0xFF00D040u),
    "blue" to ("Blue" to 0xFF0058FFu),
    "white" to ("White" to 0xFFFFFFFFu),
    "black" to ("Black" to 0xFF000000u),
)

@Composable
fun ChromaKeyPanel(ed: EditorController, c: ClipInfo, close: () -> Unit, modifier: Modifier = Modifier) {
    var ck by remember(c.id, c.chromaKey.enabled, c.chromaKey.keyColor) { mutableStateOf(c.chromaKey) }
    var pickerX by remember(c.id) { mutableStateOf<Float?>(null) }
    var pickerY by remember(c.id) { mutableStateOf<Float?>(null) }
    val scope = rememberCoroutineScope()
    val sampleTime = ed.playhead.coerceIn(c.start, (c.start + c.duration - ed.frameTicks).coerceAtLeast(c.start))

    val thumb by produceState<ImageBitmap?>(null, c.id, sampleTime / (TPS / 2), ed.timeline?.revision) {
        value = ed.rawPreviewFrame(c.id, sampleTime, 320u)
    }

    fun update(next: ChromaKeySettings, merge: Boolean) {
        ck = next
        ed.setChromaKey(next, merge = merge)
    }

    fun pickAt(normX: Double, normY: Double) {
        pickerX = normX.toFloat().coerceIn(0f, 1f)
        pickerY = normY.toFloat().coerceIn(0f, 1f)
        scope.launch {
            val sampled = ed.sampleClipColor(c.id, sampleTime, normX, normY) ?: return@launch
            update(ck.copy(enabled = true, keyColor = sampled), merge = false)
        }
    }

    ToolPanel(
        "Chroma key",
        close,
        modifier,
        tag = "chroma_key_panel",
        actions = {
            PanelAction(
                LucideIcons.CopyCheck.glyph(),
                "Apply to all",
                { ed.setChromaKey(ck, merge = false, all = true) },
                tag = "chroma_apply_to_all_button",
            )
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Reset chroma key",
                {
                    pickerX = null
                    pickerY = null
                    update(ChromaKeySettings(), merge = false)
                },
                enabled = ck.enabled,
                tag = "chroma_reset_button",
            )
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 264.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SelectChip(
                    label = if (ck.enabled) "Active" else "Off",
                    selected = ck.enabled,
                    onClick = { update(ck.copy(enabled = !ck.enabled), merge = false) },
                    tag = "chroma_enable_chip",
                )
                for ((id, pair) in CHROMA_PRESET_COLORS) {
                    val (label, col) = pair
                    val isSelected = ck.enabled && ck.keyColor == col
                    Box(
                        Modifier
                            .size(48.dp)
                            .padding(6.dp)
                            .clip(CircleShape)
                            .background(Color(col.toInt()))
                            .border(if (isSelected) 2.5.dp else 1.dp, if (isSelected) Color.White else Fc.Divider, CircleShape)
                            .clickable(role = Role.RadioButton) {
                                pickerX = null
                                pickerY = null
                                update(ck.copy(enabled = true, keyColor = col), merge = false)
                            }
                            .testTag("chroma_preset_$id")
                            .semantics {
                                contentDescription = "$label screen"
                                this.selected = isSelected
                            },
                    )
                }
            }
            if (thumb != null) {
                Spacer(Modifier.height(6.dp))
                val frame = thumb!!
                val ratio = (frame.width.toFloat() / frame.height.coerceAtLeast(1)).coerceIn(0.45f, 2.4f)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = FcSize.PanelPadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        Modifier
                            .height(78.dp)
                            .aspectRatio(ratio)
                            .clip(RoundedCornerShape(8.dp))
                            .border(1.dp, Fc.Divider, RoundedCornerShape(8.dp))
                            .pointerInput(c.id, sampleTime) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val w = size.width.toFloat().coerceAtLeast(1f)
                                    val h = size.height.toFloat().coerceAtLeast(1f)
                                    pickAt((down.position.x / w).toDouble(), (down.position.y / h).toDouble())
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!ch.pressed) break
                                        ch.consume()
                                        pickAt((ch.position.x / w).toDouble(), (ch.position.y / h).toDouble())
                                    }
                                }
                            }
                            .testTag("chroma_color_picker_frame")
                            .semantics { contentDescription = "Pick key color from frame" },
                    ) {
                        Image(frame, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                        val px = pickerX
                        val py = pickerY
                        if (px != null && py != null) {
                            Canvas(Modifier.fillMaxSize()) {
                                val pt = Offset(px * size.width, py * size.height)
                                drawCircle(Color(ck.keyColor.toInt()), 7.dp.toPx(), pt)
                                drawCircle(Color.White, 7.dp.toPx(), pt, style = Stroke(2.dp.toPx()))
                            }
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Color picker", style = FcType.Label, color = Fc.Title)
                        Spacer(Modifier.height(2.dp))
                        Text("Tap the preview frame to sample the backdrop color to remove.", style = FcType.Caption, color = Fc.Detail)
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                Modifier
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .background(Color(ck.keyColor.toInt()))
                                    .border(1.dp, Color.White, CircleShape),
                            )
                            Text(
                                if (ck.enabled) "Key active" else "Tap to enable",
                                style = FcType.Caption,
                                color = Fc.Secondary,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            SliderRow("Intensity", "${(ck.similarity * 100).roundToInt()}%") {
                FcSlider(
                    fraction = ck.similarity.toFloat().coerceIn(0f, 1f),
                    onChange = { f -> update(ck.copy(enabled = true, similarity = (f * 100).roundToInt() / 100.0), merge = true) },
                    description = "Chroma key intensity",
                    tag = "chroma_similarity_slider",
                )
            }
            Spacer(Modifier.height(4.dp))
            SliderRow("Softness", "${(ck.smoothness * 100).roundToInt()}%") {
                FcSlider(
                    fraction = ck.smoothness.toFloat().coerceIn(0f, 1f),
                    onChange = { f -> update(ck.copy(enabled = true, smoothness = (f * 100).roundToInt() / 100.0), merge = true) },
                    description = "Edge softness",
                    tag = "chroma_smoothness_slider",
                )
            }
            Spacer(Modifier.height(4.dp))
            SliderRow("Spill", "${(ck.spill * 100).roundToInt()}%") {
                FcSlider(
                    fraction = ck.spill.toFloat().coerceIn(0f, 1f),
                    onChange = { f -> update(ck.copy(enabled = true, spill = (f * 100).roundToInt() / 100.0), merge = true) },
                    description = "Spill suppression",
                    tag = "chroma_spill_slider",
                )
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}
