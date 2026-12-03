package boostlyte.vydra.ui.editor

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.expandVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import boostlyte.vydra.core.ClipKind
import boostlyte.vydra.core.Placement
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcIconButton
import boostlyte.vydra.ui.FcSize
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.Glyphs
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.glyph
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The editor: preview, transport, timeline and tools, stacked or side by side. */
@Composable
fun EditorScreen(ed: EditorController) {
    BackHandler {
        when {
            ed.activeTutorial != null -> ed.dismissTutorial()
            ed.showAudioLibrary -> ed.showAudioLibrary = false
            ed.panel != null -> ed.panel = null
            ed.submenu != Submenu.None -> ed.submenu = Submenu.None
            ed.selectedClip != null || ed.selectedTransition != null || ed.selectedCaption != null -> ed.select(null)
            else -> ed.closeEditor()
        }
    }

    val (toolkitKind, visibleTools) = currentToolkitAndTools(ed)
    var rootOffset by remember { mutableStateOf(Offset.Zero) }
    val toolBoundsInRoot = remember { mutableStateMapOf<String, Rect>() }

    LaunchedEffect(
        toolkitKind,
        visibleTools.size,
        ed.timeline == null,
        ed.busy,
        ed.panel,
        ed.showAudioLibrary,
        ed.gesture,
        ed.playing,
    ) {
        val active = ed.activeTutorial
        if (active != null && (active.kind != toolkitKind || ed.panel != null || ed.showAudioLibrary || ed.busy != null)) {
            ed.dismissTutorial()
        }
        if (ed.timeline != null && ed.busy == null && ed.panel == null && !ed.showAudioLibrary && !ed.gesture && !ed.playing) {
            delay(240)
            ed.maybeStartToolkitTutorial(toolkitKind, visibleTools)
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Fc.Black)
            .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal))
            .onGloballyPositioned { coords ->
                if (coords.isAttached) rootOffset = coords.positionInRoot()
            }
            .testTag("screen_editor"),
    ) {
        val activeTag = ed.activeTutorial?.current?.tag
        val onBoundsChanged: (String, Rect) -> Unit = { tag, rect -> toolBoundsInRoot[tag] = rect }
        if (maxWidth >= 600.dp && maxWidth > maxHeight) {
            SideBySide(ed, activeTutorialTag = activeTag, onToolBoundsChanged = onBoundsChanged)
        } else {
            Stacked(ed, activeTutorialTag = activeTag, onToolBoundsChanged = onBoundsChanged)
        }
        if (ed.showAudioLibrary) AudioLibrarySheet(ed)
        ed.activeTutorial?.let { tutorial ->
            val targetRect = tutorial.current?.tag?.let { tag ->
                toolBoundsInRoot[tag]?.translate(-rootOffset)
            }
            EditorTutorialOverlay(
                tutorial = tutorial,
                targetRect = targetRect,
                onPrev = { ed.prevTutorialStep() },
                onNext = { ed.nextTutorialStep() },
                onSkip = { ed.dismissTutorial() },
            )
        }
        ed.busy?.let { BusyOverlay(it, ed.busyProgress) }
    }
}

@Composable
private fun BusyOverlay(text: String, progress: Float?) {
    Box(Modifier.fillMaxSize().background(Fc.Scrim).clickable(enabled = true, onClick = {}), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator(color = Fc.Accent)
            Spacer(Modifier.height(16.dp))
            Text(text, style = FcType.Body, color = Fc.Title)
            if (progress != null) {
                Spacer(Modifier.height(12.dp))
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.width(220.dp).height(4.dp).clip(CircleShape),
                    color = Fc.Accent,
                    trackColor = Fc.Raised,
                )
            }
        }
    }
}

@Composable
private fun Stacked(
    ed: EditorController,
    activeTutorialTag: String?,
    onToolBoundsChanged: (String, Rect) -> Unit,
) {
    val density = LocalDensity.current
    val panel = ed.panel
    val textInput = panel as? Panel.TextInput
    val showPanel = panel != null && textInput == null
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        AnimatedVisibility(panel == null, enter = expandVertically(tween(300)) + fadeIn(tween(300)), exit = shrinkVertically(tween(300)) + fadeOut(tween(300))) {
            TopBar(ed, sideBySide = false)
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val room = maxHeight
            val minPlayer = 100.dp
            val minTimeline = if (showPanel) 110.dp else 78.dp
            // the player keeps its height when a panel opens (the top bar makes way; the timeline
            // gives up the rest)
            val default = (room + FcSize.ToolTile) * 0.55f
            val wanted = when {
                ed.playerHeight > 0f -> with(density) { ed.playerHeight.toDp() }
                showPanel && ed.basePlayerPx > 0f -> with(density) { ed.basePlayerPx.toDp() }
                else -> default
            }
            val player = wanted.coerceIn(minPlayer, max(minPlayer.value, (room - FcSize.Transport - minTimeline).value).dp)
            if (!showPanel) SideEffect { ed.basePlayerPx = with(density) { player.toPx() } }
            Column(Modifier.fillMaxSize()) {
                Preview(ed, Modifier.fillMaxWidth().height(player))
                TransportRow(ed, onResize = { dy ->
                    val now = if (ed.playerHeight > 0f) ed.playerHeight else with(density) { player.toPx() }
                    ed.playerHeight = (now + dy).coerceIn(with(density) { minPlayer.toPx() }, with(density) { (room - FcSize.Transport - minTimeline).toPx() })
                })
                Timeline(ed, Modifier.fillMaxWidth().weight(1f))
            }
        }
        when {
            showPanel -> EditorPanel(ed, panel!!)
            textInput != null -> TextInputStrip(ed, textInput)
            else -> {
                EditorToolbar(
                    ed = ed,
                    activeTutorialTag = activeTutorialTag,
                    onToolBoundsChanged = onToolBoundsChanged,
                )
                Spacer(Modifier.fillMaxWidth().windowInsetsBottomHeight(WindowInsets.navigationBars))
            }
        }
    }
}

@Composable
private fun SideBySide(
    ed: EditorController,
    activeTutorialTag: String?,
    onToolBoundsChanged: (String, Rect) -> Unit,
) {
    val density = LocalDensity.current
    val panel = ed.panel
    val textInput = panel as? Panel.TextInput
    val showPanel = panel != null && textInput == null
    BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding()) {
        val total = maxWidth
        val room = maxHeight
        val t = ed.timeline
        val aspect = if (t != null && t.height.toInt() > 0) t.width.toFloat() / t.height.toFloat() else 9f / 16f
        val available = total - 60.dp
        val default = min((maxHeight * aspect).value, (available / 2).value).dp
        val minPlayer = 160.dp
        val minTimeline = 340.dp
        val playerW = (if (ed.sideFraction > 0f) available * ed.sideFraction else default).coerceIn(minPlayer, max(minPlayer.value, (available - minTimeline).value).dp)
        Row(Modifier.fillMaxSize()) {
            // transport rail
            Column(Modifier.width(48.dp).fillMaxHeight(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                FcIconButton(Glyphs.StepBack, "Previous frame", { ed.step(-1) }, size = 40.dp, iconSize = 22.dp, modifier = Modifier.testTag("editor_previous_frame_button"))
                FcIconButton(if (ed.playing) Glyphs.Pause else Glyphs.Play, if (ed.playing) "Pause" else "Play", { ed.togglePlay() }, size = 40.dp, iconSize = 22.dp, modifier = Modifier.testTag("editor_play_button"))
                FcIconButton(Glyphs.StepForward, "Next frame", { ed.step(1) }, size = 40.dp, iconSize = 22.dp, modifier = Modifier.testTag("editor_next_frame_button"))
            }
            Preview(ed, Modifier.width(playerW).fillMaxHeight())
            // the divider between the monitor and the timeline
            Box(
                Modifier
                    .width(12.dp)
                    .fillMaxHeight()
                    .pointerInput(available) {
                        detectHorizontalDragGestures { change, dx ->
                            change.consume()
                            val now = ed.sideFraction.takeIf { it > 0f } ?: (playerW / available)
                            ed.sideFraction = (now + dx / with(density) { available.toPx() }).coerceIn(minPlayer / available, ((available - minTimeline) / available).coerceAtLeast(minPlayer / available))
                        }
                    }
                    .testTag("editor_side_by_side_divider")
                    .semantics { contentDescription = "Resize monitor" },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(width = 4.dp, height = 32.dp).clip(CircleShape).background(Fc.Detail))
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                AnimatedVisibility(!showPanel) { TopBar(ed, sideBySide = true) }
                Timeline(ed, Modifier.fillMaxWidth().weight(1f))
                when {
                    showPanel -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
                        // never more than most of the height: the timeline stays in sight
                        Box(Modifier.width(min((total - playerW - 60.dp).value, 640f).dp).heightIn(max = room * 0.72f)) { EditorPanel(ed, panel!!) }
                    }
                    textInput != null -> TextInputStrip(ed, textInput)
                    else -> {
                        EditorToolbar(
                            ed = ed,
                            activeTutorialTag = activeTutorialTag,
                            onToolBoundsChanged = onToolBoundsChanged,
                        )
                        Spacer(Modifier.fillMaxWidth().windowInsetsBottomHeight(WindowInsets.navigationBars))
                    }
                }
            }
        }
    }
}

@Composable
private fun TopBar(ed: EditorController, sideBySide: Boolean) {
    Row(Modifier.fillMaxWidth().height(FcSize.TopBar).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        FcIconButton(LucideIcons.House.glyph(), "Home", { ed.closeEditor() }, modifier = Modifier.testTag("editor_home_button"))
        Spacer(Modifier.weight(1f))
        if (sideBySide) {
            val st = ed.status
            val kf = ed.keyframeButtonState()
            FcIconButton(
                glyph = Glyphs.keyframe(filled = kf.active),
                description = if (kf.active) "Remove keyframe" else "Add keyframe",
                onClick = { ed.toggleKeyframeAtPlayhead() },
                enabled = kf.enabled,
                tint = if (kf.active) Fc.AccentLight else Fc.Icon,
                modifier = Modifier.testTag("editor_top_bar_keyframe_button"),
            )
            FcIconButton(LucideIcons.Undo2.glyph(), "Undo", { ed.undo() }, enabled = st?.canUndo == true, modifier = Modifier.testTag("editor_top_bar_undo_button"))
            FcIconButton(LucideIcons.Redo2.glyph(), "Redo", { ed.redo() }, enabled = st?.canRedo == true, modifier = Modifier.testTag("editor_top_bar_redo_button"))
            Spacer(Modifier.width(4.dp))
        }
        val (currentKind, currentTools) = currentToolkitAndTools(ed)
        FcIconButton(
            glyph = LucideIcons.CircleHelp.glyph(),
            description = "Toolkit tutorial",
            onClick = { ed.replayToolkitTutorial(currentKind, currentTools) },
            size = if (sideBySide) FcSize.TopButton else 48.dp,
            iconSize = 22.dp,
            tint = if (ed.activeTutorial != null) Fc.AccentLight else Fc.Icon,
            modifier = Modifier.testTag("editor_help_button"),
        )
        FcIconButton(
            glyph = LucideIcons.SquareDashed.glyph(),
            description = "Safe zone guides: ${ed.safeZone.label}",
            onClick = { ed.cycleSafeZone() },
            size = if (sideBySide) FcSize.TopButton else 48.dp,
            iconSize = 22.dp,
            tint = if (ed.safeZone != SafeZoneMode.OFF) Fc.AccentLight else Fc.Icon,
            modifier = Modifier.testTag("editor_safe_zone_button"),
        )
        Spacer(Modifier.width(4.dp))
        Box(
            Modifier
                .padding(end = 12.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(if ((ed.timeline?.duration ?: 0L) > 0L) Color.White else Color.White.copy(alpha = 0.4f))
                .clickable(role = Role.Button) { ed.export() }
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .testTag("editor_export_button"),
        ) {
            Text("Export", style = FcType.Button, color = Color.Black)
        }
    }
}

@Composable
private fun TransportRow(ed: EditorController, onResize: (Float) -> Unit) {
    val st = ed.status
    val kf = ed.keyframeButtonState()
    Row(Modifier.fillMaxWidth().height(FcSize.Transport).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(48.dp)
                .pointerInput(Unit) { detectVerticalDragGestures { change, dy -> change.consume(); onResize(dy) } }
                .testTag("editor_resize_player_button")
                .semantics { contentDescription = "Resize player" },
            contentAlignment = Alignment.Center,
        ) {
            boostlyte.vydra.ui.GlyphIcon(LucideIcons.ChevronsUpDown.glyph(), Fc.Icon, size = 22.dp)
        }
        Spacer(Modifier.weight(1f))
        val has = (ed.timeline?.duration ?: 0L) > 0L
        FcIconButton(Glyphs.StepBack, "Previous frame", { ed.step(-1) }, enabled = has, size = 36.dp, iconSize = 22.dp, modifier = Modifier.testTag("editor_previous_frame_button"))
        FcIconButton(if (ed.playing) Glyphs.Pause else Glyphs.Play, if (ed.playing) "Pause" else "Play", { ed.togglePlay() }, enabled = has, size = 36.dp, iconSize = 22.dp, modifier = Modifier.testTag("editor_play_button"))
        FcIconButton(Glyphs.StepForward, "Next frame", { ed.step(1) }, enabled = has, size = 36.dp, iconSize = 22.dp, modifier = Modifier.testTag("editor_next_frame_button"))
        Spacer(Modifier.weight(1f))
        FcIconButton(
            glyph = Glyphs.keyframe(filled = kf.active),
            description = if (kf.active) "Remove keyframe" else "Add keyframe",
            onClick = { ed.toggleKeyframeAtPlayhead() },
            enabled = kf.enabled,
            size = 36.dp,
            iconSize = 20.dp,
            tint = if (kf.active) Fc.AccentLight else Fc.Icon,
            modifier = Modifier.testTag("editor_keyframe_button"),
        )
        FcIconButton(LucideIcons.Undo2.glyph(), "Undo", { ed.undo() }, enabled = st?.canUndo == true, size = 36.dp, iconSize = 22.dp, modifier = Modifier.testTag("editor_undo_button"))
        FcIconButton(LucideIcons.Redo2.glyph(), "Redo", { ed.redo() }, enabled = st?.canRedo == true, size = 36.dp, iconSize = 22.dp, modifier = Modifier.testTag("editor_redo_button"))
        Spacer(Modifier.width(4.dp))
    }
}

private fun pointInsidePlacement(
    frameX: Double,
    frameY: Double,
    pl: Placement,
    padFramePx: Double,
): Boolean {
    val dx = frameX - pl.x
    val dy = frameY - pl.y
    val rad = Math.toRadians(-pl.rotation)
    val c = cos(rad)
    val s = sin(rad)
    val lx = dx * c - dy * s
    val ly = dx * s + dy * c
    val hw = (pl.width * pl.scale) / 2.0 + padFramePx
    val hh = (pl.height * pl.scale) / 2.0 + padFramePx
    return abs(lx) <= hw && abs(ly) <= hh
}

/** The program monitor: the picture at the playhead, and the selected item's frame to move it by. */
@Composable
private fun Preview(ed: EditorController, modifier: Modifier) {
    val t = ed.timeline
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val sel = ed.selectedClip
    val movable = sel != null && sel.kind != ClipKind.AUDIO && sel.kind != ClipKind.MISSING && sel.kind != ClipKind.ADJUSTMENT && ed.panel !is Panel.TextInput
    var placement by remember { mutableStateOf<Placement?>(null) }
    var overlayHits by remember { mutableStateOf<List<Pair<ULong, Placement>>>(emptyList()) }
    var isDraggingOverlay by remember { mutableStateOf(false) }
    var snapGuideX by remember { mutableStateOf(false) }
    var snapGuideY by remember { mutableStateOf(false) }

    LaunchedEffect(sel?.id, movable, t?.revision, ed.playhead) {
        if (!isDraggingOverlay) {
            placement = if (movable && sel != null) ed.placementOf(sel.id) else null
            overlayHits = if (ed.panel !is Panel.TextInput) ed.overlayPlacementsAtPlayhead() else emptyList()
        }
    }

    val latestSel by rememberUpdatedState(sel)
    val latestMovable by rememberUpdatedState(movable)
    val latestPlacement by rememberUpdatedState(placement)
    val latestOverlayHits by rememberUpdatedState(overlayHits)
    val latestTimeline by rememberUpdatedState(t)

    BoxWithConstraints(modifier.background(Fc.Black).testTag("editor_player_area"), contentAlignment = Alignment.Center) {
        val aspect = if (t != null && t.height.toInt() > 0) t.width.toFloat() / t.height.toFloat() else 9f / 16f
        // an empty project shows the whole monitor; otherwise the frame, fitted
        val empty = (t?.duration ?: 0L) == 0L
        val boxW = if (empty) maxWidth else min(maxWidth.value, maxHeight.value * aspect).dp
        val boxH = if (empty) maxHeight else boxW / aspect
        val px = with(density) { max(boxW.toPx(), boxH.toPx()) }
        LaunchedEffect(px) { ed.previewSide = px.roundToInt() }
        Box(
            Modifier
                .size(boxW, boxH)
                .border(1.dp, Fc.Raised)
                .pointerInput(t?.width, t?.height) {
                    awaitEachGesture {
                        val timelineNow = latestTimeline ?: return@awaitEachGesture
                        val frameW = timelineNow.width.toFloat().coerceAtLeast(1f)
                        val frameH = timelineNow.height.toFloat().coerceAtLeast(1f)
                        val k = (size.width / frameW).coerceAtLeast(1e-4f) // screen px per frame px

                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downFx = (down.position.x / k).toDouble()
                        val downFy = (down.position.y / k).toDouble()
                        val padFramePx = (with(density) { 24.dp.toPx() } / k).toDouble()

                        var activeClipId: ULong? = null
                        var rawP: Placement? = null
                        var tappedToSelect = false

                        val curSel = latestSel
                        val curMovable = latestMovable
                        val curPl = latestPlacement
                        val insideSelected = curMovable && curSel != null && curPl != null &&
                            pointInsidePlacement(downFx, downFy, curPl, padFramePx)

                        if (insideSelected && curSel != null && curPl != null) {
                            activeClipId = curSel.id
                            rawP = curPl
                        } else {
                            val hit = if (ed.panel !is Panel.TextInput) {
                                latestOverlayHits.firstOrNull { (_, pl) ->
                                    pointInsidePlacement(downFx, downFy, pl, padFramePx)
                                }
                            } else {
                                null
                            }
                            if (hit != null) {
                                activeClipId = hit.first
                                rawP = hit.second
                                placement = hit.second
                                if (curSel?.id != hit.first) {
                                    tappedToSelect = true
                                    ed.select(hit.first)
                                }
                            } else if (curMovable && curSel != null && curPl != null) {
                                activeClipId = curSel.id
                                rawP = curPl
                            }
                        }

                        var moved = false
                        var snapState = 0
                        var prevPressedCount = 1
                        var lastSent: Placement? = null

                        while (true) {
                            val ev = awaitPointerEvent()
                            val pressedCount = ev.changes.count { it.pressed }
                            if (pressedCount == 0) break

                            // Ignore centroid/zoom jumps on the exact frame a finger lands or lifts
                            if (pressedCount != prevPressedCount) {
                                prevPressedCount = pressedCount
                                if (moved) ev.changes.forEach { it.consume() }
                                continue
                            }

                            val pan = ev.calculatePan()
                            val zoom = ev.calculateZoom()
                            val rot = ev.calculateRotation()
                            val slop = viewConfiguration.touchSlop * 0.6f
                            if (!moved && (pressedCount > 1 || pan.getDistance() > slop) && ev.changes.any { it.positionChanged() }) {
                                moved = true
                                if (activeClipId != null && rawP != null) {
                                    isDraggingOverlay = true
                                }
                            }

                            val p = rawP
                            val clipId = activeClipId
                            if (moved && clipId != null && p != null) {
                                val nxRaw = p.x + pan.x / k
                                val nyRaw = p.y + pan.y / k
                                val ns = (p.scale * zoom).coerceIn(0.15, 8.0)
                                val nrRaw = p.rotation + rot
                                rawP = Placement(x = nxRaw, y = nyRaw, width = p.width, height = p.height, scale = ns, rotation = nrRaw)

                                val fw = frameW.toDouble()
                                val fh = frameH.toDouble()
                                var nx = nxRaw
                                var ny = nyRaw
                                var nr = nrRaw
                                var snapped = 0
                                val cxSnap = abs(nx - fw / 2.0) < fw * 0.018
                                if (cxSnap) {
                                    nx = fw / 2.0
                                    snapped = snapped or 1
                                }
                                val cySnap = abs(ny - fh / 2.0) < fh * 0.018
                                if (cySnap) {
                                    ny = fh / 2.0
                                    snapped = snapped or 2
                                }
                                if (abs(rot) > 0.01f || pressedCount > 1) {
                                    val r45 = Math.round(nr / 45.0) * 45.0
                                    if (abs(nr - r45) < 4.5) {
                                        nr = r45
                                        snapped = snapped or 4
                                    }
                                }
                                if (snapped != snapState) {
                                    if ((snapped and snapState.inv()) != 0) {
                                        haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                    }
                                    snapState = snapped
                                }
                                snapGuideX = cxSnap
                                snapGuideY = cySnap

                                val q = Placement(x = nx, y = ny, width = p.width, height = p.height, scale = ns, rotation = nr)
                                placement = q
                                lastSent = q
                                ed.setPlacement(clipId, q, merge = true, commit = false)
                                ev.changes.forEach { it.consume() }
                            } else if (moved) {
                                ev.changes.forEach { it.consume() }
                            }
                        }

                        isDraggingOverlay = false
                        snapGuideX = false
                        snapGuideY = false
                        val clipId = activeClipId
                        val finalP = lastSent
                        if (moved && clipId != null && finalP != null) {
                            ed.commitPlacement(clipId, finalP)
                        } else if (!moved && !tappedToSelect) {
                            ed.togglePlay()
                        }
                    }
                }
                .semantics { contentDescription = "Preview" },
        ) {
            ed.picture?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            // the text being typed, where the new clip will put it
            if (ed.typing.isNotBlank() && t != null) {
                val k = with(density) { boxW.toPx() } / t.width.toFloat()
                val px = minOf(t.width, t.height).toFloat() * 0.1f * k
                Text(
                    ed.typing,
                    style = androidx.compose.ui.text.TextStyle(
                        fontFamily = boostlyte.vydra.ui.Inter,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        fontSize = with(density) { px.toSp() },
                        color = Color.White,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    ),
                    modifier = Modifier.align(Alignment.Center).fillMaxWidth(),
                )
            }
            val pl = placement
            if (movable && pl != null && t != null) {
                Canvas(Modifier.fillMaxSize()) {
                    if (isDraggingOverlay && snapGuideX) {
                        drawLine(
                            color = Fc.AccentLight.copy(alpha = 0.85f),
                            start = Offset(size.width / 2f, 0f),
                            end = Offset(size.width / 2f, size.height),
                            strokeWidth = 1.5.dp.toPx(),
                        )
                    }
                    if (isDraggingOverlay && snapGuideY) {
                        drawLine(
                            color = Fc.AccentLight.copy(alpha = 0.85f),
                            start = Offset(0f, size.height / 2f),
                            end = Offset(size.width, size.height / 2f),
                            strokeWidth = 1.5.dp.toPx(),
                        )
                    }
                    val k = size.width / t.width.toFloat()
                    val w = (pl.width * pl.scale * k).toFloat()
                    val h = (pl.height * pl.scale * k).toFloat()
                    val cx = (pl.x * k).toFloat()
                    val cy = (pl.y * k).toFloat()
                    val a = Math.toRadians(pl.rotation).toFloat()
                    val corners = listOf(-w / 2 to -h / 2, w / 2 to -h / 2, w / 2 to h / 2, -w / 2 to h / 2).map { (x, y) ->
                        Offset(cx + x * cos(a) - y * sin(a), cy + x * sin(a) + y * cos(a))
                    }
                    val path = Path().apply {
                        moveTo(corners[0].x, corners[0].y)
                        for (c in corners.drop(1)) lineTo(c.x, c.y)
                        close()
                    }
                    drawPath(path, Color.White, style = Stroke(2.dp.toPx()))
                }
            }
            if (ed.safeZone != SafeZoneMode.OFF) {
                SafeZoneOverlay(ed.safeZone)
            }
            if (ed.optimizingPreview) {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .clip(CircleShape)
                        .background(Fc.Layer1.copy(alpha = 0.78f))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                        .testTag("editor_proxy_badge"),
                ) {
                    Text("Optimizing preview…", style = FcType.Badge, color = Fc.Title)
                }
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.SafeZoneOverlay(mode: SafeZoneMode) {
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val dash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))
        val dangerTint = Fc.Negative.copy(alpha = 0.14f)
        val guideStroke = Color.White.copy(alpha = 0.52f)
        val dangerStroke = Fc.AccentLight.copy(alpha = 0.75f)
        val strokePx = 1.dp.toPx()

        when (mode) {
            SafeZoneMode.OFF -> Unit
            SafeZoneMode.SHORTS -> {
                // Top notch / channel header clearance (10%)
                val topH = h * 0.10f
                drawRect(dangerTint, Offset.Zero, Size(w, topH))
                // Bottom title / caption / audio ticker bar (22%)
                val botH = h * 0.22f
                drawRect(dangerTint, Offset(0f, h - botH), Size(w, botH))
                // Right-hand engagement stack (like, comment, share, remix)
                val rightW = w * 0.16f
                val rightTop = h * 0.38f
                val rightH = (h - botH - rightTop).coerceAtLeast(0f)
                if (rightH > 0f) {
                    drawRect(dangerTint, Offset(w - rightW, rightTop), Size(rightW, rightH))
                    drawRect(
                        color = dangerStroke,
                        topLeft = Offset(w - rightW, rightTop),
                        size = Size(rightW, rightH),
                        style = Stroke(width = strokePx, pathEffect = dash),
                    )
                }
                drawLine(dangerStroke, Offset(0f, topH), Offset(w, topH), strokePx, pathEffect = dash)
                drawLine(dangerStroke, Offset(0f, h - botH), Offset(w, h - botH), strokePx, pathEffect = dash)
                // Inner safe framing rect
                val padX = w * 0.05f
                drawRect(
                    color = guideStroke,
                    topLeft = Offset(padX, topH),
                    size = Size((w - padX - rightW).coerceAtLeast(0f), (h - topH - botH).coerceAtLeast(0f)),
                    style = Stroke(width = strokePx, pathEffect = dash),
                )
            }
            SafeZoneMode.LONG_FORM -> {
                // 90% inner title-safe box + bottom 13% player scrubber clearance
                val padX = w * 0.05f
                val padY = h * 0.05f
                val botH = h * 0.13f
                drawRect(dangerTint, Offset(0f, h - botH), Size(w, botH))
                drawLine(dangerStroke, Offset(0f, h - botH), Offset(w, h - botH), strokePx, pathEffect = dash)
                drawRect(
                    color = guideStroke,
                    topLeft = Offset(padX, padY),
                    size = Size((w - 2f * padX).coerceAtLeast(0f), (h - 2f * padY).coerceAtLeast(0f)),
                    style = Stroke(width = strokePx, pathEffect = dash),
                )
            }
            SafeZoneMode.THIRDS -> {
                // 3x3 rule-of-thirds + subtle center cross
                drawLine(guideStroke, Offset(w / 3f, 0f), Offset(w / 3f, h), strokePx)
                drawLine(guideStroke, Offset(2f * w / 3f, 0f), Offset(2f * w / 3f, h), strokePx)
                drawLine(guideStroke, Offset(0f, h / 3f), Offset(w, h / 3f), strokePx)
                drawLine(guideStroke, Offset(0f, 2f * h / 3f), Offset(w, 2f * h / 3f), strokePx)
                val cross = 8.dp.toPx()
                drawLine(dangerStroke, Offset(w / 2f - cross, h / 2f), Offset(w / 2f + cross, h / 2f), strokePx)
                drawLine(dangerStroke, Offset(w / 2f, h / 2f - cross), Offset(w / 2f, h / 2f + cross), strokePx)
            }
        }
    }
    Box(
        Modifier
            .align(Alignment.TopEnd)
            .padding(8.dp)
            .clip(CircleShape)
            .background(Fc.Layer1.copy(alpha = 0.80f))
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .testTag("editor_safe_zone_badge"),
    ) {
        Text(mode.label, style = FcType.Badge, color = Fc.AccentLight)
    }
}

@Suppress("unused")
private fun Dp.half() = this / 2
