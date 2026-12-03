package boostlyte.vydra.ui.editor

import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import boostlyte.vydra.core.ClipInfo
import boostlyte.vydra.core.ClipKind
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.Glyph
import boostlyte.vydra.ui.GlyphIcon
import kotlin.math.roundToInt

/** Each distinct toolbar context that can show a first-visit contextual walkthrough. */
enum class ToolkitKind(val key: String, val title: String) {
    MAIN("main", "Editor Toolkit"),
    ADD_AUDIO("add_audio", "Audio Toolkit"),
    FILES("files", "Files Toolkit"),
    VIDEO_CLIP("video_clip", "Video Clip Toolkit"),
    IMAGE_CLIP("image_clip", "Image Clip Toolkit"),
    AUDIO_CLIP("audio_clip", "Audio Clip Toolkit"),
    TEXT_CLIP("text_clip", "Text Clip Toolkit"),
    STICKER_CLIP("sticker_clip", "Sticker Toolkit"),
    ADJUST_CLIP("adjust_clip", "Adjust Layer Toolkit"),
    RETIME("retime", "Retime Toolkit"),
    CLIP_AUDIO("clip_audio", "Clip Audio Toolkit"),
    CAPTIONS("captions", "Caption Toolkit"),
}

data class TutorialStep(
    val tag: String,
    val title: String,
    val description: String,
    val glyph: Glyph,
)

data class ActiveToolkitTutorial(
    val kind: ToolkitKind,
    val steps: List<TutorialStep>,
    val index: Int = 0,
) {
    val current: TutorialStep? get() = steps.getOrNull(index)
    val isFirst: Boolean get() = index <= 0
    val isLast: Boolean get() = index >= steps.lastIndex
}

object ToolkitTutorialPrefs {
    private const val PREF_NAME = "vydra_toolkit_tutorials"
    private const val KEY_PREFIX = "seen_"

    fun isSeen(context: Context, kind: ToolkitKind): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean("$KEY_PREFIX${kind.key}", false)

    fun markSeen(context: Context, kind: ToolkitKind) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("$KEY_PREFIX${kind.key}", true)
            .apply()
    }

    fun resetAll(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}

object ToolkitTutorialCatalog {

    fun resolveToolkit(
        submenu: Submenu,
        clip: ClipInfo?,
        hasCaptionSelection: Boolean,
    ): ToolkitKind = when {
        submenu == Submenu.AddAudio -> ToolkitKind.ADD_AUDIO
        submenu == Submenu.Files -> ToolkitKind.FILES
        clip != null && submenu == Submenu.Retime -> ToolkitKind.RETIME
        clip != null && submenu == Submenu.ClipAudio -> ToolkitKind.CLIP_AUDIO
        clip != null -> when (clip.kind) {
            ClipKind.VIDEO -> ToolkitKind.VIDEO_CLIP
            ClipKind.IMAGE -> ToolkitKind.IMAGE_CLIP
            ClipKind.AUDIO -> ToolkitKind.AUDIO_CLIP
            ClipKind.TEXT -> ToolkitKind.TEXT_CLIP
            ClipKind.STICKER -> ToolkitKind.STICKER_CLIP
            ClipKind.ADJUSTMENT -> ToolkitKind.ADJUST_CLIP
            ClipKind.BLANK, ClipKind.MISSING -> ToolkitKind.VIDEO_CLIP
        }
        hasCaptionSelection -> ToolkitKind.CAPTIONS
        else -> ToolkitKind.MAIN
    }

    fun descriptionFor(tag: String, label: String): String = DESCRIPTIONS[tag]
        ?: "Use $label to edit this part of your project."

    fun buildSteps(tools: List<Tool>): List<TutorialStep> =
        tools.map { tool ->
            TutorialStep(
                tag = tool.tag,
                title = tool.label,
                description = descriptionFor(tool.tag, tool.label),
                glyph = tool.glyph,
            )
        }

    private val DESCRIPTIONS = mapOf(
        // Main / Add toolkit
        "editor_tool_overlay" to "Layer a photo or video above your main track for B-roll or picture-in-picture.",
        "editor_tool_audio" to "Open the Audio toolkit to add music, sound FX, voiceovers, or AI voices.",
        "editor_tool_text" to "Add titles, hooks, or on-screen callout text anywhere on your timeline.",
        "editor_tool_stickers" to "Place shapes, arrows, badges, and reaction stickers onto the frame.",
        "editor_tool_adjust_layer" to "Add an adjustment layer that grades every video clip beneath it.",
        "editor_tool_captions" to "Generate online word-level captions and style how they animate.",
        "editor_tool_auto_assemble" to "Match your imported visuals to your Scene Map and caption timings automatically.",
        "editor_tool_pacing" to "Batch-add Ken Burns motion, cut transitions, or retention zoom keyframes.",
        "editor_tool_files" to "Import media files, overlays, or whole folders directly from device storage.",
        "editor_tool_blank" to "Insert a clean blank spacer clip onto the main track.",
        "editor_tool_aspect_ratio" to "Switch project framing between 9:16 Shorts, 16:9 YouTube, 1:1, and more.",
        "editor_tool_canvas" to "Customize the canvas background color, blur, or fill around your video.",

        // Add Audio toolkit
        "editor_tool_audio_files" to "Browse and import music or audio files stored on your phone.",
        "editor_tool_sfx" to "Drop studio sound effects like whooshes, pops, impacts, and chimes.",
        "editor_tool_voiceover" to "Record a live voiceover directly onto the timeline with your mic.",
        "editor_tool_text_to_speech" to "Turn your script into an offline Kokoro AI voiceover with chunked pacing.",
        "editor_tool_extract_audio_file" to "Pull the audio track out of any video file and add it to the timeline.",

        // Files toolkit
        "editor_tool_files_visual" to "Pick photos or videos from your files to add to the main track.",
        "editor_tool_files_overlay" to "Pick photos or videos from your files to layer as overlays.",
        "editor_tool_files_folder" to "Import an entire folder of clips or B-roll images in one step.",

        // Clip tools (video / image / audio / text / sticker / adjustment)
        "editor_tool_split" to "Cut the selected clip cleanly at the playhead position.",
        "editor_tool_delete" to "Remove the selected clip from the timeline.",
        "editor_tool_retime_submenu" to "Open Retime to change playback speed, build speed ramps, or freeze a frame.",
        "editor_tool_audio_submenu" to "Open Clip Audio to adjust volume, fades, voice EQ, beats, or trim silence.",
        "editor_tool_adjust" to "Fine-tune brightness, contrast, saturation, exposure, and temperature.",
        "editor_tool_filters" to "Apply curated color looks and film presets to the clip.",
        "editor_tool_effects" to "Add stylized pixel effects such as glow, blur, vignette, or chromatic grain.",
        "editor_tool_mask" to "Reveal only a shaped region of the clip with feathering.",
        "editor_tool_blend" to "Control how this layer blends with clips underneath it.",
        "editor_tool_chroma_key" to "Pick and key out a green screen or solid background color.",
        "editor_tool_crop" to "Trim the edges of the video or image frame cleanly.",
        "editor_tool_animation" to "Add smooth fade, slide, or zoom intro and outro animations.",
        "editor_tool_opacity" to "Adjust how transparent or solid this clip appears on screen.",
        "editor_tool_flip_h" to "Mirror the picture horizontally left-to-right.",
        "editor_tool_flip_v" to "Flip the picture upside down vertically.",
        "editor_tool_switch_track" to "Move this clip between the main track and an overlay lane.",
        "editor_tool_duplicate" to "Create an exact copy of the selected clip right next to it.",
        "editor_tool_replace" to "Swap this clip's media file while keeping its timing and edits.",

        // Text / Sticker / Speech / Audio clip tools
        "editor_tool_edit_text" to "Edit the wording of this text overlay.",
        "editor_tool_style" to "Customize font, color, outline, shadow, background, and alignment.",
        "editor_tool_edit_sticker" to "Swap the sticker icon or change its accent color.",
        "editor_tool_edit_speech" to "Edit the script, change the offline Kokoro voice, or tweak pace and pitch.",
        "editor_tool_volume" to "Set clip volume, mute audio, or auto-duck music under speech.",
        "editor_tool_fade" to "Add smooth audio fade-in and fade-out ramps.",
        "editor_tool_voice_fx" to "Shape voice clarity with studio EQ presets and vocal polish.",
        "editor_tool_beats" to "Detect musical beats automatically or drop beat markers at the playhead.",
        "editor_tool_denoise" to "Reduce background hum, hiss, and room noise from spoken audio.",
        "editor_tool_silence" to "Detect dead air and jump-cut silent pauses automatically.",

        // Retime & Clip Audio extra tools
        "editor_tool_speed" to "Speed up or slow down the clip from 0.1× to 10×.",
        "editor_tool_speed_curve" to "Build smooth velocity ramps across different moments of the clip.",
        "editor_tool_freeze" to "Turn the frame at the playhead into a held still shot.",
        "editor_tool_extract_audio" to "Separate this video's sound onto its own editable audio lane.",

        // Caption tools
        "editor_tool_edit_caption" to "Fix or rewrite this caption's words.",
        "editor_tool_caption_style" to "Adjust caption size, position, animation style, and highlight color.",
        "editor_tool_delete_caption" to "Remove this caption segment from the timeline.",
    )
}

/**
 * Responsive spotlight + pointer callout overlay pointing directly at the active tool icon.
 */
@Composable
fun EditorTutorialOverlay(
    tutorial: ActiveToolkitTutorial,
    targetRect: Rect?,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val step = tutorial.current ?: return
    val density = LocalDensity.current

    val animLeft = remember(tutorial.kind) { Animatable(targetRect?.left ?: 0f) }
    val animTop = remember(tutorial.kind) { Animatable(targetRect?.top ?: 0f) }
    val animRight = remember(tutorial.kind) { Animatable(targetRect?.right ?: 0f) }
    val animBottom = remember(tutorial.kind) { Animatable(targetRect?.bottom ?: 0f) }
    var snappedInitial by remember(tutorial.kind) { mutableStateOf(targetRect != null && targetRect.width > 1f) }

    LaunchedEffect(tutorial.kind, targetRect) {
        val r = targetRect
        if (r != null && r.width > 1f && r.height > 1f) {
            if (!snappedInitial) {
                animLeft.snapTo(r.left)
                animTop.snapTo(r.top)
                animRight.snapTo(r.right)
                animBottom.snapTo(r.bottom)
                snappedInitial = true
            } else {
                val spec = tween<Float>(220)
                launch { animLeft.animateTo(r.left, spec) }
                launch { animTop.animateTo(r.top, spec) }
                launch { animRight.animateTo(r.right, spec) }
                launch { animBottom.animateTo(r.bottom, spec) }
            }
        }
    }

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
            .testTag("editor_tutorial_overlay"),
    ) {
        val screenW = with(density) { maxWidth.toPx() }
        val screenH = with(density) { maxHeight.toPx() }
        val hasRect = targetRect != null && targetRect.width > 1f && targetRect.height > 1f

        val padPx = with(density) { 5.dp.toPx() }
        val spotLeft = (animLeft.value - padPx).coerceIn(0f, screenW)
        val spotTop = (animTop.value - padPx).coerceIn(0f, screenH)
        val spotRight = (animRight.value + padPx).coerceIn(0f, screenW)
        val spotBottom = (animBottom.value + padPx).coerceIn(0f, screenH)
        val spotW = (spotRight - spotLeft).coerceAtLeast(0f)
        val spotH = (spotBottom - spotTop).coerceAtLeast(0f)
        val spotCenterX = if (hasRect) (spotLeft + spotRight) / 2f else screenW / 2f
        val placeBelow = hasRect && spotTop < screenH * 0.42f

        var cardWidthPx by remember { mutableIntStateOf(0) }
        var cardHeightPx by remember { mutableIntStateOf(0) }

        val arrowHeightPx = with(density) { 10.dp.toPx() }
        val arrowHalfW = with(density) { 9.dp.toPx() }
        val gapPx = with(density) { 10.dp.toPx() }
        val sideMarginPx = with(density) { 14.dp.toPx() }

        // Dimmed backdrop with punched-out spotlight + glowing accent border + directional pointer
        Canvas(
            Modifier
                .fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen),
        ) {
            drawRect(Color.Black.copy(alpha = 0.74f))
            if (hasRect && spotW > 2f && spotH > 2f) {
                val radius = CornerRadius(14.dp.toPx(), 14.dp.toPx())
                drawRoundRect(
                    color = Color.Transparent,
                    topLeft = Offset(spotLeft, spotTop),
                    size = Size(spotW, spotH),
                    cornerRadius = radius,
                    blendMode = BlendMode.Clear,
                )
                drawRoundRect(
                    color = Fc.AccentLight,
                    topLeft = Offset(spotLeft, spotTop),
                    size = Size(spotW, spotH),
                    cornerRadius = radius,
                    style = Stroke(width = 2.dp.toPx()),
                )

                val tipX = spotCenterX.coerceIn(sideMarginPx + arrowHalfW + 8f, screenW - sideMarginPx - arrowHalfW - 8f)
                val pointerPath = Path()
                if (placeBelow) {
                    val tipY = spotBottom + 2.dp.toPx()
                    val baseY = tipY + arrowHeightPx
                    pointerPath.moveTo(tipX, tipY)
                    pointerPath.lineTo(tipX - arrowHalfW, baseY)
                    pointerPath.lineTo(tipX + arrowHalfW, baseY)
                    pointerPath.close()
                } else {
                    val tipY = spotTop - 2.dp.toPx()
                    val baseY = tipY - arrowHeightPx
                    pointerPath.moveTo(tipX, tipY)
                    pointerPath.lineTo(tipX - arrowHalfW, baseY)
                    pointerPath.lineTo(tipX + arrowHalfW, baseY)
                    pointerPath.close()
                }
                drawPath(pointerPath, color = Fc.Panel)
            }
        }

        val cardX = if (cardWidthPx > 0) {
            (spotCenterX - cardWidthPx / 2f)
                .coerceIn(sideMarginPx, (screenW - cardWidthPx - sideMarginPx).coerceAtLeast(sideMarginPx))
        } else {
            sideMarginPx
        }

        val cardY = when {
            !hasRect || cardHeightPx == 0 -> (screenH * 0.42f - cardHeightPx / 2f)
                .coerceIn(sideMarginPx, (screenH - cardHeightPx - sideMarginPx).coerceAtLeast(sideMarginPx))
            placeBelow -> (spotBottom + gapPx + arrowHeightPx)
                .coerceIn(sideMarginPx, (screenH - cardHeightPx - sideMarginPx).coerceAtLeast(sideMarginPx))
            else -> (spotTop - gapPx - arrowHeightPx - cardHeightPx)
                .coerceIn(sideMarginPx, (screenH - cardHeightPx - sideMarginPx).coerceAtLeast(sideMarginPx))
        }

        // Responsive callout card anchored directly toward the spotlighted icon
        Box(
            Modifier
                .fillMaxSize()
                .navigationBarsPadding(),
        ) {
            Column(
                Modifier
                    .offset { IntOffset(cardX.roundToInt(), cardY.roundToInt()) }
                    .onSizeChanged {
                        cardWidthPx = it.width
                        cardHeightPx = it.height
                    }
                    .widthIn(min = 240.dp, max = 356.dp)
                    .fillMaxWidth(0.90f)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Fc.Panel)
                    .border(1.dp, Fc.Hairline, RoundedCornerShape(18.dp))
                    .padding(14.dp)
                    .testTag("editor_tutorial_card"),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        Modifier
                            .clip(CircleShape)
                            .background(Fc.Accent.copy(alpha = 0.16f))
                            .border(1.dp, Fc.Hairline, CircleShape)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            tutorial.kind.title,
                            style = FcType.Badge,
                            color = Fc.AccentLight,
                            maxLines = 1,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${tutorial.index + 1} / ${tutorial.steps.size}",
                            style = FcType.Caption,
                            color = Fc.Secondary,
                            modifier = Modifier.testTag("tutorial_step_counter"),
                        )
                        Spacer(Modifier.width(4.dp))
                        Box(
                            Modifier
                                .heightIn(min = 48.dp)
                                .widthIn(min = 48.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button, onClick = onSkip)
                                .padding(horizontal = 10.dp)
                                .testTag("tutorial_skip_button")
                                .semantics { contentDescription = "Skip tutorial" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Skip", style = FcType.Caption.copy(fontWeight = FontWeight.Medium), color = Fc.Secondary)
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Fc.Raised)
                            .border(1.dp, Fc.Divider, RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        GlyphIcon(step.glyph, Fc.AccentLight, size = 20.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            step.title,
                            style = FcType.Header.copy(fontSize = 16.sp),
                            color = Fc.Title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("tutorial_step_title"),
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            step.description,
                            style = FcType.BodySmall,
                            color = Fc.Body,
                            modifier = Modifier.testTag("tutorial_step_description"),
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                val frac = ((tutorial.index + 1).toFloat() / tutorial.steps.size.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape),
                    color = Fc.Accent,
                    trackColor = Fc.Divider,
                )

                Spacer(Modifier.height(8.dp))

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End,
                ) {
                    if (!tutorial.isFirst) {
                        Box(
                            Modifier
                                .heightIn(min = 48.dp)
                                .widthIn(min = 64.dp)
                                .clip(CircleShape)
                                .background(Fc.Raised)
                                .clickable(role = Role.Button, onClick = onPrev)
                                .padding(horizontal = 16.dp)
                                .testTag("tutorial_back_button"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Back", style = FcType.Label, color = Fc.Body)
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .widthIn(min = 72.dp)
                            .clip(CircleShape)
                            .background(Fc.Accent)
                            .clickable(role = Role.Button, onClick = onNext)
                            .padding(horizontal = 18.dp)
                            .testTag("tutorial_next_button"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (tutorial.isLast) "Got it" else "Next",
                            style = FcType.Label.copy(fontWeight = FontWeight.SemiBold),
                            color = Color.White,
                        )
                    }
                }
            }
        }
    }
}
