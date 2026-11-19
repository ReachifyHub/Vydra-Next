package boostlyte.vydra.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import boostlyte.vydra.core.AutoAssemblePreview
import boostlyte.vydra.core.TPS
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcSize
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.GlyphIcon
import boostlyte.vydra.ui.Inter
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.PanelAction
import boostlyte.vydra.ui.PrimaryButton
import boostlyte.vydra.ui.SelectChip
import boostlyte.vydra.ui.ToolPanel
import boostlyte.vydra.ui.glyph
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
fun AutoAssemblePanel(ed: EditorController, close: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val hasCaptions = ed.hasGeneratedCaptions

    var applyKenBurns by remember { mutableStateOf(true) }
    var applyTransitions by remember { mutableStateOf(true) }
    var preview by remember { mutableStateOf<AutoAssemblePreview?>(null) }
    var assembling by remember { mutableStateOf(false) }

    LaunchedEffect(hasCaptions, ed.sceneMapDraft, ed.timeline?.revision) {
        preview = ed.previewAutoAssemble(ed.sceneMapDraft)
    }

    ToolPanel(
        title = "Auto assemble",
        onClose = close,
        modifier = modifier.imePadding(),
        tag = "auto_assemble_panel",
        actions = if (hasCaptions && ed.sceneMapDraft.isNotEmpty()) {
            {
                PanelAction(
                    LucideIcons.Trash2.glyph(),
                    "Clear scene map",
                    { ed.sceneMapDraft = "" },
                    enabled = !assembling,
                    tag = "auto_assemble_clear_button",
                )
            }
        } else {
            null
        },
    ) {
        val pad = Modifier.padding(horizontal = FcSize.PanelPadding)
        if (!hasCaptions) {
            Column(
                pad
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Fc.Raised)
                    .padding(16.dp)
                    .testTag("auto_assemble_captions_gate"),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GlyphIcon(LucideIcons.Captions.glyph(), Fc.Title, size = 20.dp)
                    Text("Captions required", style = FcType.Header, color = Fc.Title)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Auto Assemble aligns your scenes and imported images using the voiceover word timestamps from generated captions. Generate captions first, review or edit them if needed, then come back to assemble.",
                    style = FcType.BodySmall,
                    color = Fc.Secondary,
                )
                if (ed.duration <= 0L) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Add a voiceover or audio track to the timeline first before generating captions.",
                        style = FcType.Caption,
                        color = Fc.Detail,
                    )
                }
                Spacer(Modifier.height(14.dp))
                PrimaryButton(
                    text = "Generate Captions",
                    onClick = { ed.panel = Panel.Captions },
                    enabled = ed.duration > 0L,
                    tag = "auto_assemble_generate_captions_button",
                )
            }
            Spacer(Modifier.height(16.dp))
            return@ToolPanel
        }

        Column(Modifier.fillMaxWidth()) {
            Row(
                pad.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Scene map", style = FcType.Label, color = Fc.Secondary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectChip(
                        label = "Paste",
                        selected = false,
                        onClick = {
                            if (assembling) return@SelectChip
                            val pasted = clipboard.getText()?.text.orEmpty()
                            if (pasted.isNotBlank()) {
                                ed.sceneMapDraft = pasted
                            } else {
                                ed.showMessage("Clipboard has no text to paste.")
                            }
                        },
                        tag = "auto_assemble_paste_button",
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Box(
                pad
                    .fillMaxWidth()
                    .heightIn(min = 96.dp, max = 156.dp)
                    .border(1.dp, Fc.Divider, RoundedCornerShape(12.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                BasicTextField(
                    value = ed.sceneMapDraft,
                    onValueChange = { if (!assembling) ed.sceneMapDraft = it },
                    textStyle = TextStyle(fontFamily = Inter, fontSize = 15.sp, color = Fc.Title),
                    cursorBrush = SolidColor(Fc.Title),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("auto_assemble_scene_map_input"),
                    decorationBox = { inner ->
                        if (ed.sceneMapDraft.isEmpty()) {
                            Text(
                                "Scene 1: Paste your spoken scene text...\nScene 2: Each scene aligns to caption timestamps.",
                                style = FcType.BodySmall,
                                color = Fc.Detail,
                            )
                        }
                        inner()
                    },
                )
            }

            val p = preview
            val parseError = p?.parseError
            if (parseError != null && ed.sceneMapDraft.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    parseError,
                    style = FcType.BodySmall,
                    color = Fc.Negative,
                    modifier = pad.testTag("auto_assemble_error_text"),
                )
            }

            Spacer(Modifier.height(12.dp))
            Row(
                pad.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SelectChip(
                    label = "Ken Burns",
                    selected = applyKenBurns,
                    onClick = { if (!assembling) applyKenBurns = !applyKenBurns },
                    tag = "auto_assemble_ken_burns_chip",
                )
                SelectChip(
                    label = "Transitions",
                    selected = applyTransitions,
                    onClick = { if (!assembling) applyTransitions = !applyTransitions },
                    tag = "auto_assemble_transitions_chip",
                )
            }

            if (p != null) {
                Spacer(Modifier.height(12.dp))
                Column(
                    pad
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Fc.Raised)
                        .padding(14.dp)
                        .testTag("auto_assemble_summary_card"),
                ) {
                    Text("Confirmation summary", style = FcType.Label, color = Fc.Title)
                    Spacer(Modifier.height(8.dp))
                    SummaryRow("Voiceover duration", formatDurationSec(p.voiceoverDurationSec))
                    SummaryRow("Scenes detected", p.scenesDetected.toString())
                    SummaryRow("Images matched", "${p.imagesMatched} / ${p.imagesAvailable} available")
                    SummaryRow("Scenes matched", "${p.scenesMatched} / ${p.scenesDetected}")

                    val unmatchedLabel = if (p.unmatchedScenes.isEmpty()) {
                        "None"
                    } else {
                        "${p.unmatchedScenes.size} (${p.unmatchedScenes.joinToString(", ") { "Scene $it" }})"
                    }
                    SummaryRow(
                        label = "Unmatched scenes",
                        value = unmatchedLabel,
                        valueColor = if (p.unmatchedScenes.isEmpty()) Fc.Secondary else Fc.Negative,
                    )

                    if (p.scenesMatched > 0 && p.imagesMatched < p.scenesMatched) {
                        Spacer(Modifier.height(6.dp))
                        HorizontalDivider(color = Fc.Divider, thickness = 1.dp)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Need ${p.scenesMatched - p.imagesMatched} more image(s) from Files so every matched scene has artwork.",
                            style = FcType.Caption,
                            color = Fc.Negative,
                        )
                    } else if (p.scenesDetected > 0 && p.scenesMatched == 0 && p.parseError == null) {
                        Spacer(Modifier.height(6.dp))
                        HorizontalDivider(color = Fc.Divider, thickness = 1.dp)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "None of the scenes matched the transcript words. Check that your Scene Map matches the voiceover.",
                            style = FcType.Caption,
                            color = Fc.Negative,
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            PrimaryButton(
                text = if (assembling) "Assembling…" else "Assemble",
                onClick = {
                    if (assembling) return@PrimaryButton
                    assembling = true
                    scope.launch {
                        val result = ed.runAutoAssemble(
                            sceneMap = ed.sceneMapDraft,
                            applyKenBurns = applyKenBurns,
                            applyTransitions = applyTransitions,
                        )
                        assembling = false
                        if (result != null) {
                            val note = buildString {
                                append("Assembled ${result.placedClips} scenes")
                                if (result.unmatchedScenes.isNotEmpty()) {
                                    append(" (${result.unmatchedScenes.size} unmatched)")
                                }
                            }
                            ed.showMessage(note)
                            close()
                        }
                    }
                },
                modifier = pad,
                enabled = p?.canAssemble == true && !assembling,
                tag = "auto_assemble_run_button",
            )
            Spacer(Modifier.height(14.dp))
        }
    }
}

@Composable
private fun SummaryRow(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color = Fc.Title,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = FcType.BodySmall, color = Fc.Secondary)
        Text(value, style = FcType.BodySmall, color = valueColor)
    }
}

private fun formatDurationSec(seconds: Double): String {
    if (!seconds.isFinite() || seconds <= 0.0) return "0:00"
    val clock = TimelineMath.clock((seconds * TPS).toLong())
    return String.format(Locale.US, "%s (%.1fs)", clock, seconds)
}
