package boostlyte.vydra.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import boostlyte.vydra.core.ClipInfo
import boostlyte.vydra.core.ClipKind
import boostlyte.vydra.core.SilenceAnalysis
import boostlyte.vydra.core.SilencePreset
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcSize
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.GlyphIcon
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.PrimaryButton
import boostlyte.vydra.ui.SelectChip
import boostlyte.vydra.ui.ToolPanel
import boostlyte.vydra.ui.glyph

@Composable
fun SilencePanel(
    ed: EditorController,
    c: ClipInfo,
    close: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var preset by remember { mutableStateOf(SilencePreset.BALANCED) }
    var analyzing by remember { mutableStateOf(true) }
    var result by remember { mutableStateOf<Result<SilenceAnalysis>?>(null) }

    LaunchedEffect(c.id, preset, ed.timeline?.revision) {
        analyzing = true
        result = ed.analyzeClipSilence(c.id, preset)
        analyzing = false
    }

    val analysis = result?.getOrNull()
    val errorMsg = result?.exceptionOrNull()?.message

    ToolPanel(
        title = "Jump-cut silence",
        onClose = close,
        modifier = modifier,
        tag = "silence_panel",
    ) {
        Text(
            "Sensitivity",
            style = FcType.Caption,
            color = Fc.Secondary,
            modifier = Modifier.padding(horizontal = FcSize.PanelPadding),
        )
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = FcSize.PanelPadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (p in SilencePreset.entries) {
                SelectChip(
                    label = p.label,
                    selected = preset == p,
                    onClick = { preset = p },
                    tag = "silence_preset_${p.id}",
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = FcSize.PanelPadding)
                .clip(RoundedCornerShape(16.dp))
                .background(Fc.Raised)
                .border(1.dp, Fc.Divider, RoundedCornerShape(16.dp))
                .padding(14.dp),
        ) {
            when {
                analyzing -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            color = Fc.Accent,
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Text("Scanning pauses in ${c.name}…", style = FcType.BodySmall, color = Fc.Body)
                    }
                }
                errorMsg != null -> {
                    Text(errorMsg, style = FcType.BodySmall, color = Fc.Secondary)
                }
                analysis != null -> {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        SilenceStat(
                            label = "Pauses found",
                            value = analysis.pauseCount.toString(),
                            highlight = analysis.pauseCount > 0,
                        )
                        SilenceStat(
                            label = "Time saved",
                            value = TimelineMath.seconds1(analysis.savedTicks),
                            highlight = analysis.savedTicks > 0L,
                        )
                        SilenceStat(
                            label = "New length",
                            value = TimelineMath.seconds1((analysis.originalDurationTicks - analysis.savedTicks).coerceAtLeast(0L)),
                            highlight = false,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (analysis.pauseCount > 0) {
                            "Removes dead air with breath padding and keeps captions & keyframes in sync."
                        } else {
                            "No long silent gaps detected with ${preset.label} sensitivity. Try Tight for faster cuts."
                        },
                        style = FcType.Caption,
                        color = Fc.Detail,
                    )
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        PrimaryButton(
            text = if (analysis != null && analysis.pauseCount > 0) {
                "Remove ${analysis.pauseCount} pause${if (analysis.pauseCount == 1) "" else "s"}"
            } else {
                "No pauses to remove"
            },
            onClick = { ed.removeClipSilence(preset) },
            enabled = !analyzing && analysis != null && analysis.pauseCount > 0,
            modifier = Modifier.padding(horizontal = FcSize.PanelPadding),
            tag = "silence_remove_button",
        )
        Spacer(Modifier.height(14.dp))
    }
}

@Composable
private fun SilenceStat(label: String, value: String, highlight: Boolean) {
    Column {
        Text(label, style = FcType.Caption, color = Fc.Detail)
        Spacer(Modifier.height(2.dp))
        Text(
            value,
            style = FcType.Header,
            color = if (highlight) Fc.AccentLight else Fc.Title,
        )
    }
}

@Composable
fun PacingPanel(
    ed: EditorController,
    close: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val mainClips = ed.mainClips
    val hasVisualMain = mainClips.any { it.kind == ClipKind.VIDEO || it.kind == ClipKind.IMAGE }
    val hasMotion = mainClips.any { it.motion.isNotEmpty() }
    val hasTransitions = ed.timeline?.transitions?.isNotEmpty() == true
    val canAddTransitions = mainClips.size >= 2

    val punchTarget = remember(ed.selectedClip?.id, ed.playhead, ed.timeline?.revision) {
        val sel = ed.selectedClip
        if (sel != null && (sel.kind == ClipKind.VIDEO || sel.kind == ClipKind.IMAGE)) {
            sel
        } else {
            mainClips.firstOrNull {
                ed.playhead >= it.start && ed.playhead < it.start + it.duration &&
                    (it.kind == ClipKind.VIDEO || it.kind == ClipKind.IMAGE)
            } ?: mainClips
                .filter { it.kind == ClipKind.VIDEO || it.kind == ClipKind.IMAGE }
                .maxByOrNull { it.duration }
        }
    }

    var intervalSec by remember { mutableDoubleStateOf(5.0) }
    var syncToBeats by remember { mutableStateOf(false) }
    var zoomScale by remember { mutableDoubleStateOf(1.12) }

    ToolPanel(
        title = "Retention & pacing",
        onClose = close,
        modifier = modifier,
        tag = "pacing_panel",
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = FcSize.PanelPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. B-Roll Ken Burns motion
            PacingSectionCard(
                icon = LucideIcons.Film,
                title = "B-Roll Ken Burns motion",
                subtitle = "Varied non-repeating zoom & pan motion across main-track clips.",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PacingActionPill(
                        label = "Apply Ken Burns",
                        filled = true,
                        enabled = hasVisualMain,
                        onClick = { ed.applyBatchKenBurns(clear = false) },
                        tag = "pacing_ken_burns_apply",
                        modifier = Modifier.weight(1f),
                    )
                    PacingActionPill(
                        label = "Clear",
                        filled = false,
                        enabled = hasMotion,
                        onClick = { ed.applyBatchKenBurns(clear = true) },
                        tag = "pacing_ken_burns_clear",
                    )
                }
            }

            // 2. Batch transitions
            PacingSectionCard(
                icon = LucideIcons.Sparkles,
                title = "Seamless cut transitions",
                subtitle = "Adds varied 0.35s transitions across every cut while keeping captions aligned.",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PacingActionPill(
                        label = "Add transitions",
                        filled = true,
                        enabled = canAddTransitions,
                        onClick = { ed.applyBatchTransitions(clear = false) },
                        tag = "pacing_transitions_apply",
                        modifier = Modifier.weight(1f),
                    )
                    PacingActionPill(
                        label = "Clear",
                        filled = false,
                        enabled = hasTransitions,
                        onClick = { ed.applyBatchTransitions(clear = true) },
                        tag = "pacing_transitions_clear",
                    )
                }
            }

            // 3. Retention punch-in zoom
            PacingSectionCard(
                icon = LucideIcons.Zap,
                title = "Retention punch-in zoom",
                subtitle = if (punchTarget != null) {
                    "Target: ${punchTarget.name}"
                } else {
                    "Add or select a video/photo clip to generate smooth zoom jumps."
                },
            ) {
                Text("Timing", style = FcType.Caption, color = Fc.Detail)
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SelectChip("3s", selected = !syncToBeats && intervalSec == 3.0, onClick = { syncToBeats = false; intervalSec = 3.0 }, tag = "pacing_interval_3s")
                    SelectChip("5s", selected = !syncToBeats && intervalSec == 5.0, onClick = { syncToBeats = false; intervalSec = 5.0 }, tag = "pacing_interval_5s")
                    SelectChip("8s", selected = !syncToBeats && intervalSec == 8.0, onClick = { syncToBeats = false; intervalSec = 8.0 }, tag = "pacing_interval_8s")
                    SelectChip("On beats", selected = syncToBeats, onClick = { syncToBeats = true }, tag = "pacing_interval_beats")
                }
                Spacer(Modifier.height(10.dp))
                Text("Zoom intensity", style = FcType.Caption, color = Fc.Detail)
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SelectChip("1.08×", selected = zoomScale == 1.08, onClick = { zoomScale = 1.08 }, tag = "pacing_zoom_108")
                    SelectChip("1.12×", selected = zoomScale == 1.12, onClick = { zoomScale = 1.12 }, tag = "pacing_zoom_112")
                    SelectChip("1.18×", selected = zoomScale == 1.18, onClick = { zoomScale = 1.18 }, tag = "pacing_zoom_118")
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PacingActionPill(
                        label = "Apply punch zoom",
                        filled = true,
                        enabled = punchTarget != null,
                        onClick = { ed.applyRetentionPunchZoom(intervalSec, zoomScale, syncToBeats, clear = false) },
                        tag = "pacing_punch_apply",
                        modifier = Modifier.weight(1f),
                    )
                    PacingActionPill(
                        label = "Clear",
                        filled = false,
                        enabled = punchTarget != null && punchTarget.visualKeyframes.isNotEmpty(),
                        onClick = { ed.applyRetentionPunchZoom(intervalSec, zoomScale, syncToBeats, clear = true) },
                        tag = "pacing_punch_clear",
                    )
                }
            }
        }
        Spacer(Modifier.height(14.dp))
    }
}

@Composable
private fun PacingSectionCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    content: @Composable () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Fc.Raised)
            .border(1.dp, Fc.Divider, RoundedCornerShape(16.dp))
            .padding(14.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlyphIcon(icon.glyph(), Fc.AccentLight, size = 18.dp)
            Text(title, style = FcType.Label, color = Fc.Title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(4.dp))
        Text(subtitle, style = FcType.Caption, color = Fc.Detail)
        Spacer(Modifier.height(10.dp))
        content()
    }
}

@Composable
private fun PacingActionPill(
    label: String,
    filled: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .then(
                if (filled) {
                    Modifier.background(if (enabled) Fc.Accent else Fc.Accent.copy(alpha = 0.35f))
                } else {
                    Modifier.border(1.dp, if (enabled) Fc.Divider else Fc.Divider.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = FcType.Label,
            color = if (filled) {
                if (enabled) Color.White else Color.White.copy(alpha = 0.45f)
            } else {
                if (enabled) Fc.Body else Fc.Disabled
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
