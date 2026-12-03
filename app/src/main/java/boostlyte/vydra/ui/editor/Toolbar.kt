package boostlyte.vydra.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import boostlyte.vydra.core.ClipInfo
import boostlyte.vydra.core.ClipKind
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcSize
import boostlyte.vydra.ui.Glyph
import boostlyte.vydra.ui.GlyphIcon
import boostlyte.vydra.ui.Glyphs
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.ToolTile
import boostlyte.vydra.ui.glyph
import kotlin.math.roundToInt

/** One tool on the bar. */
data class Tool(val tag: String, val label: String, val glyph: Glyph, val enabled: Boolean = true, val active: Boolean = false, val onClick: () -> Unit)

internal fun currentToolkitAndTools(ed: EditorController): Pair<ToolkitKind, List<Tool>> {
    val clip = ed.selectedClip
    val caption = ed.selectedCaptionInfo
    val tools = when {
        ed.submenu == Submenu.AddAudio -> addAudioTools(ed)
        ed.submenu == Submenu.Files -> filesTools(ed)
        clip != null && ed.submenu == Submenu.Retime -> retimeTools(ed, clip)
        clip != null && ed.submenu == Submenu.ClipAudio -> clipAudioTools(ed, clip)
        clip != null -> clipTools(ed, clip)
        caption != null -> captionTools(ed, caption.id)
        else -> addTools(ed)
    }
    val kind = ToolkitTutorialCatalog.resolveToolkit(
        submenu = ed.submenu,
        clip = clip,
        hasCaptionSelection = caption != null,
    )
    return kind to tools
}

/**
 * The tool bar under the timeline: what can be added when nothing is selected, the selected
 * clip's tools otherwise, and the submenus some of them open.
 */
@Composable
fun EditorToolbar(
    ed: EditorController,
    modifier: Modifier = Modifier,
    activeTutorialTag: String? = null,
    onToolBoundsChanged: (String, Rect) -> Unit = { _, _ -> },
) {
    val clip = ed.selectedClip
    val caption = ed.selectedCaptionInfo
    val (_, tools) = currentToolkitAndTools(ed)
    val back: (() -> Unit)? = when {
        ed.submenu == Submenu.AddAudio -> { { ed.submenu = Submenu.None } }
        ed.submenu == Submenu.Files -> { { ed.submenu = Submenu.None } }
        clip != null && ed.submenu == Submenu.Retime -> { { ed.submenu = Submenu.None } }
        clip != null && ed.submenu == Submenu.ClipAudio -> { { ed.submenu = Submenu.None } }
        clip != null -> { { ed.select(null) } }
        caption != null -> { { ed.selectedCaption = null } }
        else -> null
    }
    // a submenu's back button goes up a level (a double chevron); a clip's clears the selection
    ToolRow(
        tools = tools,
        back = back,
        deep = clip != null && (ed.submenu == Submenu.Retime || ed.submenu == Submenu.ClipAudio),
        modifier = modifier,
        activeTutorialTag = activeTutorialTag,
        onToolBoundsChanged = onToolBoundsChanged,
    )
}

@Composable
private fun ToolRow(
    tools: List<Tool>,
    back: (() -> Unit)?,
    deep: Boolean,
    modifier: Modifier,
    activeTutorialTag: String?,
    onToolBoundsChanged: (String, Rect) -> Unit,
) {
    val density = LocalDensity.current
    val scrollState = rememberScrollState()
    var rowBounds by remember { mutableStateOf<Rect?>(null) }
    val tileBounds = remember { mutableStateMapOf<String, Rect>() }

    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .height(FcSize.ToolTile)
            .onGloballyPositioned { coords ->
                if (coords.isAttached) {
                    val r = coords.boundsInRoot()
                    if (rowBounds != r) rowBounds = r
                }
            },
    ) {
        // with a back button the tools start clear of it and centre in what is left
        val start = if (back != null) 43.5.dp else 0.dp
        val end = if (back != null) 15.dp else 0.dp
        val fits = FcSize.ToolTile * tools.size <= maxWidth - start - end

        LaunchedEffect(activeTutorialTag, tools.size, fits) {
            if (!fits && activeTutorialTag != null) {
                withFrameNanos { }
                val target = tileBounds[activeTutorialTag]
                val row = rowBounds
                if (target != null && row != null && row.width > 1f) {
                    val startPx = with(density) { start.toPx() }
                    val endPx = with(density) { end.toPx() }
                    val padPx = with(density) { 10.dp.toPx() }
                    val visibleLeft = row.left + startPx + padPx
                    val visibleRight = row.right - endPx - padPx
                    if (target.left < visibleLeft || target.right > visibleRight) {
                        val visibleCenter = (visibleLeft + visibleRight) / 2f
                        val delta = target.center.x - visibleCenter
                        val desired = (scrollState.value + delta).roundToInt().coerceIn(0, scrollState.maxValue)
                        if (desired != scrollState.value) {
                            scrollState.animateScrollTo(desired)
                        }
                    }
                }
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .then(if (fits) Modifier else Modifier.horizontalScroll(scrollState))
                .padding(start = start, end = end),
            horizontalArrangement = if (fits) Arrangement.Center else Arrangement.Start,
        ) {
            for (t in tools) {
                ToolTile(
                    glyph = t.glyph,
                    label = t.label,
                    onClick = t.onClick,
                    modifier = Modifier.onGloballyPositioned { coords ->
                        if (coords.isAttached) {
                            val r = coords.boundsInRoot()
                            if (tileBounds[t.tag] != r) {
                                tileBounds[t.tag] = r
                                onToolBoundsChanged(t.tag, r)
                            }
                        }
                    },
                    enabled = t.enabled,
                    active = t.active,
                    tag = t.tag,
                )
            }
        }
        if (back != null) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .width(48.dp)
                    .height(FcSize.ToolTile)
                    .background(Brush.horizontalGradient(0.7f to Fc.Black, 1f to Color.Transparent)),
            )
            Box(
                Modifier
                    // level with the top of the tool row, not centred in it
                    .align(Alignment.TopStart)
                    .padding(start = 10.dp)
                    .size(width = 28.dp, height = 58.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Fc.Raised)
                    .clickable(role = Role.Button, onClick = back)
                    .testTag("editor_toolbar_back")
                    .semantics { contentDescription = "Back" },
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon((if (deep) LucideIcons.ChevronsLeft else LucideIcons.ChevronLeft).glyph(), Fc.Icon, size = 20.dp)
            }
        }
    }
}

private fun addTools(ed: EditorController) = listOf(
    Tool("editor_tool_overlay", "Overlay", LucideIcons.PictureInPicture2.glyph()) { ed.addOverlay(PickKind.PhotosAndVideos) },
    Tool("editor_tool_audio", "Audio", LucideIcons.Music.glyph()) { ed.submenu = Submenu.AddAudio },
    Tool("editor_tool_text", "Text", LucideIcons.Type.glyph()) { ed.panel = Panel.TextInput(null) },
    Tool("editor_tool_stickers", "Stickers", LucideIcons.Smile.glyph()) { ed.panel = Panel.StickerPicker(null) },
    Tool("editor_tool_adjust_layer", "Adjust layer", LucideIcons.Layers.glyph()) { ed.addAdjustmentClip() },
    Tool("editor_tool_captions", "Captions", LucideIcons.Captions.glyph(), enabled = ed.duration > 0) { ed.panel = Panel.Captions },
    Tool("editor_tool_auto_assemble", "Auto assemble", LucideIcons.WandSparkles.glyph()) { ed.panel = Panel.AutoAssemble },
    Tool("editor_tool_pacing", "Pacing", LucideIcons.Zap.glyph()) { ed.panel = Panel.Pacing },
    Tool("editor_tool_files", "Files", LucideIcons.File.glyph()) { ed.submenu = Submenu.Files },
    Tool("editor_tool_blank", "Blank", LucideIcons.RectangleHorizontal.glyph()) { ed.addBlank() },
    Tool("editor_tool_aspect_ratio", "Aspect ratio", LucideIcons.Ratio.glyph()) { ed.panel = Panel.AspectRatio },
    Tool("editor_tool_canvas", "Canvas", LucideIcons.PaintBucket.glyph()) { ed.panel = Panel.Canvas },
)

private fun addAudioTools(ed: EditorController) = listOf(
    Tool("editor_tool_audio_files", "Audio", LucideIcons.Music.glyph()) { ed.openAudioLibrary() },
    Tool("editor_tool_sfx", "Sound FX", LucideIcons.Zap.glyph()) { ed.submenu = Submenu.None; ed.panel = Panel.Sfx },
    Tool("editor_tool_voiceover", "Voiceover", LucideIcons.Mic.glyph()) { ed.submenu = Submenu.None; ed.panel = Panel.Voiceover },
    Tool("editor_tool_text_to_speech", "Text to speech", LucideIcons.Speech.glyph()) { ed.submenu = Submenu.None; ed.panel = Panel.Speech(null) },
    Tool("editor_tool_extract_audio_file", "Extract audio", LucideIcons.AudioLines.glyph()) { ed.extractAudioFromFile() },
)

private fun filesTools(ed: EditorController) = listOf(
    Tool("editor_tool_files_visual", "Images and videos", LucideIcons.Images.glyph()) { ed.addMedia(PickKind.FilesVisual) },
    Tool("editor_tool_files_overlay", "Overlay files", LucideIcons.PictureInPicture2.glyph()) { ed.addOverlay(PickKind.FilesVisual) },
    Tool("editor_tool_files_folder", "Import folder", LucideIcons.FolderOpen.glyph()) { ed.addMedia(PickKind.FolderVisual) },
)

/** Whether the playhead is far enough inside [c] to split it (two frames from each end). */
private fun canSplit(ed: EditorController, c: ClipInfo): Boolean {
    val margin = ed.frameTicks * 2
    return ed.playhead >= c.start + margin && ed.playhead <= c.start + c.duration - margin
}

private fun clipTools(ed: EditorController, c: ClipInfo): List<Tool> {
    val split = Tool("editor_tool_split", "Split", LucideIcons.Scissors.glyph(), enabled = canSplit(ed, c)) { ed.split() }
    val delete = Tool("editor_tool_delete", "Delete", LucideIcons.Trash2.glyph()) { ed.delete() }
    val duplicate = Tool("editor_tool_duplicate", "Duplicate", LucideIcons.CopyPlus.glyph()) { ed.duplicate() }
    val replace = Tool("editor_tool_replace", "Replace", LucideIcons.Replace.glyph()) { ed.replaceSelected() }
    val onMain = ed.isMain(c.id)
    val picture = listOfNotNull(
        Tool("editor_tool_adjust", "Adjust", LucideIcons.SlidersHorizontal.glyph()) { ed.panel = Panel.Adjust },
        Tool("editor_tool_filters", "Filters", LucideIcons.SwatchBook.glyph()) { ed.panel = Panel.Filters },
        if (onMain) Tool("editor_tool_effects", "Effects", LucideIcons.WandSparkles.glyph()) { ed.panel = Panel.Effects } else null,
        Tool("editor_tool_mask", "Mask", LucideIcons.CircleDashed.glyph(), active = ed.panel == Panel.Mask || c.mask.shape != boostlyte.vydra.core.MaskShape.NONE) { ed.panel = Panel.Mask },
        Tool("editor_tool_blend", "Blend", LucideIcons.Blend.glyph(), active = ed.panel == Panel.Blend || c.blendMode != boostlyte.vydra.core.BlendModeKind.NORMAL) { ed.panel = Panel.Blend },
        Tool("editor_tool_chroma_key", "Chroma key", LucideIcons.Pipette.glyph(), active = ed.panel == Panel.ChromaKey || c.chromaKey.enabled) { ed.panel = Panel.ChromaKey },
        Tool("editor_tool_crop", "Crop", LucideIcons.Crop.glyph()) { ed.panel = Panel.Crop },
        Tool("editor_tool_animation", "Animation", LucideIcons.Sparkles.glyph()) { ed.panel = Panel.Animation },
        Tool("editor_tool_opacity", "Opacity", Glyphs.Checker) { ed.panel = Panel.Opacity },
        // Lucide names these by their axis line: "flip-vertical-2" has left/right arrows (a mirror)
        // one-tap toggles with no on/off look: the preview shows which way the picture faces
        Tool("editor_tool_flip_h", "Mirror", LucideIcons.FlipVertical2.glyph()) { ed.toggleMirror() },
        Tool("editor_tool_flip_v", "Flip", LucideIcons.FlipHorizontal2.glyph()) { ed.toggleFlip() },
        Tool("editor_tool_switch_track", if (onMain) "To overlay" else "To main", LucideIcons.ArrowUpDown.glyph()) { ed.switchTrack() },
    )
    return when (c.kind) {
        ClipKind.MISSING -> listOf(delete, replace)
        ClipKind.TEXT -> listOf(
            Tool("editor_tool_edit_text", "Edit text", LucideIcons.Keyboard.glyph()) { ed.panel = Panel.TextInput(c.id) },
            Tool("editor_tool_style", "Style", LucideIcons.Paintbrush.glyph()) { ed.panel = Panel.TextStyle },
            Tool("editor_tool_animation", "Animation", LucideIcons.Sparkles.glyph()) { ed.panel = Panel.Animation },
            Tool("editor_tool_opacity", "Opacity", Glyphs.Checker) { ed.panel = Panel.Opacity },
            split, delete, duplicate,
        )
        ClipKind.STICKER -> listOf(
            Tool("editor_tool_edit_sticker", "Sticker", LucideIcons.Smile.glyph(), active = ed.panel is Panel.StickerPicker) { ed.panel = Panel.StickerPicker(c.id) },
            Tool("editor_tool_blend", "Blend", LucideIcons.Blend.glyph(), active = ed.panel == Panel.Blend || c.blendMode != boostlyte.vydra.core.BlendModeKind.NORMAL) { ed.panel = Panel.Blend },
            Tool("editor_tool_animation", "Animation", LucideIcons.Sparkles.glyph()) { ed.panel = Panel.Animation },
            Tool("editor_tool_opacity", "Opacity", Glyphs.Checker) { ed.panel = Panel.Opacity },
            Tool("editor_tool_flip_h", "Mirror", LucideIcons.FlipVertical2.glyph()) { ed.toggleMirror() },
            Tool("editor_tool_flip_v", "Flip", LucideIcons.FlipHorizontal2.glyph()) { ed.toggleFlip() },
            split, delete, duplicate,
        )
        ClipKind.ADJUSTMENT -> listOf(
            Tool("editor_tool_adjust", "Adjust", LucideIcons.SlidersHorizontal.glyph(), active = ed.panel == Panel.Adjust) { ed.panel = Panel.Adjust },
            Tool("editor_tool_filters", "Filters", LucideIcons.SwatchBook.glyph(), active = ed.panel == Panel.Filters) { ed.panel = Panel.Filters },
            Tool("editor_tool_effects", "Effects", LucideIcons.WandSparkles.glyph(), active = ed.panel == Panel.Effects) { ed.panel = Panel.Effects },
            Tool("editor_tool_animation", "Animation", LucideIcons.Sparkles.glyph(), active = ed.panel == Panel.Animation) { ed.panel = Panel.Animation },
            Tool("editor_tool_opacity", "Opacity", Glyphs.Checker, active = ed.panel == Panel.Opacity) { ed.panel = Panel.Opacity },
            split, delete, duplicate,
        )
        ClipKind.AUDIO -> listOfNotNull(
            if (c.speech) Tool("editor_tool_edit_speech", "Edit speech", LucideIcons.Speech.glyph()) { ed.panel = Panel.Speech(c.id) } else null,
            split, delete,
            Tool("editor_tool_volume", "Volume", (if (c.muted) LucideIcons.VolumeX else LucideIcons.Volume2).glyph()) { ed.panel = Panel.Volume },
            Tool("editor_tool_fade", "Fade", LucideIcons.ChartSpline.glyph()) { ed.panel = Panel.Fade },
            Tool("editor_tool_voice_fx", "Voice FX", LucideIcons.Headphones.glyph(), active = ed.panel == Panel.VoiceFx || c.audioEffect.isActive) { ed.panel = Panel.VoiceFx },
            Tool("editor_tool_beats", "Beats", LucideIcons.Activity.glyph(), active = ed.panel == Panel.Beats || c.beatMarkers.isNotEmpty()) { ed.panel = Panel.Beats },
            Tool("editor_tool_denoise", "Denoise", LucideIcons.AudioWaveform.glyph()) { ed.panel = Panel.Denoise },
            Tool("editor_tool_silence", "Silence", LucideIcons.Scissors.glyph(), active = ed.panel == Panel.Silence) { ed.panel = Panel.Silence },
            duplicate, replace,
        )
        ClipKind.BLANK -> listOf(split, delete, duplicate, replace)
        ClipKind.IMAGE -> listOf(split, delete) + picture + listOf(duplicate, replace)
        ClipKind.VIDEO -> listOfNotNull(
            split, delete,
            Tool("editor_tool_retime_submenu", "Retime", LucideIcons.Timer.glyph()) { ed.submenu = Submenu.Retime },
            if (c.hasAudio) Tool("editor_tool_audio_submenu", "Audio", (if (c.muted) LucideIcons.VolumeX else LucideIcons.Volume2).glyph()) { ed.submenu = Submenu.ClipAudio } else null,
        ) + picture + listOf(duplicate, replace)
    }
}

private fun captionTools(ed: EditorController, id: ULong) = listOf(
    Tool("editor_tool_edit_caption", "Edit text", LucideIcons.Keyboard.glyph()) { ed.panel = Panel.TextInput(null, caption = id) },
    Tool("editor_tool_caption_style", "Style", LucideIcons.Paintbrush.glyph()) { ed.panel = Panel.Captions },
    Tool("editor_tool_delete_caption", "Delete", LucideIcons.Trash2.glyph()) { ed.deleteCaption(id) },
)

private fun retimeTools(ed: EditorController, c: ClipInfo) = listOf(
    Tool("editor_tool_speed", "Speed", LucideIcons.Gauge.glyph(), active = ed.panel == Panel.Speed) { ed.panel = Panel.Speed },
    Tool("editor_tool_speed_curve", "Curve", LucideIcons.ChartSpline.glyph(), active = ed.panel == Panel.SpeedCurve || c.speedCurve.size >= 2) { ed.panel = Panel.SpeedCurve },
    Tool("editor_tool_freeze", "Freeze", LucideIcons.Snowflake.glyph(), enabled = ed.playhead >= c.start && ed.playhead < c.start + c.duration - ed.frameTicks) { ed.freeze() },
)

private fun clipAudioTools(ed: EditorController, c: ClipInfo) = listOf(
    Tool("editor_tool_volume", "Volume", (if (c.muted) LucideIcons.VolumeX else LucideIcons.Volume2).glyph(), active = ed.panel == Panel.Volume) { ed.panel = Panel.Volume },
    Tool("editor_tool_fade", "Fade", LucideIcons.ChartSpline.glyph(), active = ed.panel == Panel.Fade) { ed.panel = Panel.Fade },
    Tool("editor_tool_voice_fx", "Voice FX", LucideIcons.Headphones.glyph(), active = ed.panel == Panel.VoiceFx || c.audioEffect.isActive) { ed.panel = Panel.VoiceFx },
    Tool("editor_tool_beats", "Beats", LucideIcons.Activity.glyph(), active = ed.panel == Panel.Beats || c.beatMarkers.isNotEmpty()) { ed.panel = Panel.Beats },
    Tool("editor_tool_denoise", "Denoise", LucideIcons.AudioWaveform.glyph(), active = ed.panel == Panel.Denoise) { ed.panel = Panel.Denoise },
    Tool("editor_tool_silence", "Silence", LucideIcons.Scissors.glyph(), active = ed.panel == Panel.Silence) { ed.panel = Panel.Silence },
    Tool("editor_tool_extract_audio", "Extract audio", LucideIcons.AudioLines.glyph(), enabled = c.speed < 5.0) { ed.extractAudio() },
)

@Suppress("unused")
private val minTile = Modifier.widthIn(min = FcSize.ToolTile)
