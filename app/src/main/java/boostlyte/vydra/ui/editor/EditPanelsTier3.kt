package boostlyte.vydra.ui.editor

import android.media.MediaPlayer
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import boostlyte.vydra.core.AudioEqSettings
import boostlyte.vydra.core.BuiltInSfxCatalog
import boostlyte.vydra.core.ClipInfo
import boostlyte.vydra.core.StickerCatalog
import boostlyte.vydra.core.StickerKind
import boostlyte.vydra.core.TPS
import boostlyte.vydra.core.VoiceEffectPreset
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcSize
import boostlyte.vydra.ui.FcSlider
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.GlyphIcon
import boostlyte.vydra.ui.Glyphs
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.PanelAction
import boostlyte.vydra.ui.PresetTile
import boostlyte.vydra.ui.SelectChip
import boostlyte.vydra.ui.SliderRow
import boostlyte.vydra.ui.ToolPanel
import boostlyte.vydra.ui.glyph
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun StickerPickerPanel(
    ed: EditorController,
    panel: Panel.StickerPicker,
    close: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val editingClip = remember(panel.clip, ed.timeline?.revision) {
        val cid = panel.clip ?: return@remember null
        ed.timeline?.lanes?.asSequence()?.flatMap { it.clips }?.firstOrNull { it.id == cid }
    }
    var selectedCategory by remember { mutableStateOf<StickerKind?>(null) }
    var chosenColor by remember(editingClip?.id, editingClip?.stickerColor) {
        mutableStateOf(editingClip?.stickerColor ?: StickerCatalog.COLOR_PALETTE.first())
    }
    val activeStickerId = editingClip?.stickerId.orEmpty()
    val filtered = remember(selectedCategory) {
        if (selectedCategory == null) StickerCatalog.ALL
        else StickerCatalog.ALL.filter { it.kind == selectedCategory }
    }

    val editingDef = remember(activeStickerId) { StickerCatalog.find(activeStickerId) }
    val showColorPalette = editingDef?.colorable ?: (selectedCategory != StickerKind.EMOJI)

    ToolPanel(
        title = if (editingClip != null) "Sticker & shape" else "Add sticker",
        onClose = close,
        modifier = modifier,
        tag = "sticker_picker_panel",
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SelectChip(
                label = "All",
                selected = selectedCategory == null,
                onClick = { selectedCategory = null },
                tag = "sticker_cat_all",
            )
            for (kind in StickerKind.entries) {
                SelectChip(
                    label = kind.label,
                    selected = selectedCategory == kind,
                    onClick = { selectedCategory = kind },
                    tag = "sticker_cat_${kind.name.lowercase()}",
                )
            }
        }

        if (showColorPalette) {
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = FcSize.PanelPadding, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for ((idx, swatch) in StickerCatalog.COLOR_PALETTE.withIndex()) {
                    val isSelected = chosenColor == swatch
                    Box(
                        Modifier
                            .size(48.dp)
                            .padding(8.dp)
                            .clip(CircleShape)
                            .background(Color(swatch.toInt()))
                            .border(
                                width = if (isSelected) 2.5.dp else 1.dp,
                                color = if (isSelected) Color.White else Fc.Divider,
                                shape = CircleShape,
                            )
                            .clickable(role = Role.RadioButton) {
                                chosenColor = swatch
                                if (editingClip != null && activeStickerId.isNotEmpty()) {
                                    ed.setSticker(editingClip.id, activeStickerId, swatch)
                                }
                            }
                            .testTag("sticker_color_$idx")
                            .semantics {
                                contentDescription = "Sticker color ${idx + 1}"
                                this.selected = isSelected
                            },
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        LazyVerticalGrid(
            columns = GridCells.Adaptive(84.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 228.dp)
                .padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(filtered, key = { it.id }) { def ->
                val selected = editingClip != null && activeStickerId == def.id
                val previewColor = if (def.colorable) chosenColor else def.defaultColor
                PresetTile(
                    name = def.label,
                    selected = selected,
                    onClick = {
                        val applyColor = if (def.colorable) {
                            chosenColor
                        } else {
                            def.defaultColor
                        }
                        if (editingClip != null) {
                            ed.setSticker(editingClip.id, def.id, applyColor)
                        } else {
                            ed.addSticker(def.id, applyColor)
                        }
                    },
                    tag = "sticker_item_${def.id}",
                ) {
                    if (def.kind == StickerKind.EMOJI && def.emoji.isNotEmpty()) {
                        Text(
                            text = def.emoji,
                            fontSize = 32.sp,
                        )
                    } else {
                        Canvas(
                            Modifier
                                .fillMaxSize()
                                .padding(10.dp),
                        ) {
                            val drawSize = size.minDimension
                            drawIntoCanvas { canvas ->
                                val native = canvas.nativeCanvas
                                native.save()
                                native.translate(size.width * 0.5f, size.height * 0.5f)
                                StickerCatalog.drawSticker(native, def.id, previewColor.toInt(), drawSize)
                                native.restore()
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
fun BeatsPanel(
    ed: EditorController,
    c: ClipInfo,
    close: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rel = (ed.playhead - c.start).coerceIn(0L, c.duration)
    val tol = maxOf(ed.frameTicks * 2, (TPS * 0.08).toLong())
    val hasBeatAtPlayhead = c.beatMarkers.any { abs(it - rel) <= tol }
    val insideClip = ed.playhead >= c.start && ed.playhead <= c.start + c.duration

    ToolPanel(
        title = "Beats",
        onClose = close,
        modifier = modifier,
        tag = "beats_panel",
        actions = {
            if (c.beatMarkers.isNotEmpty()) {
                PanelAction(
                    LucideIcons.ChevronLeft.glyph(),
                    "Previous beat",
                    { ed.jumpBeatMarker(next = false) },
                    tag = "beats_prev_button",
                )
                PanelAction(
                    LucideIcons.ChevronRight.glyph(),
                    "Next beat",
                    { ed.jumpBeatMarker(next = true) },
                    tag = "beats_next_button",
                )
            }
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Clear beat markers",
                { ed.clearBeatMarkers() },
                enabled = c.beatMarkers.isNotEmpty(),
                tag = "beats_clear_action",
            )
        },
    ) {
        Text(
            text = if (c.beatMarkers.isEmpty()) {
                "Tap + Beat along the waveform or auto-detect rhythmic hits."
            } else {
                "${c.beatMarkers.size} beat marker${if (c.beatMarkers.size == 1) "" else "s"} • at ${TimelineMath.clock(rel)}"
            },
            style = FcType.Caption,
            color = Fc.Secondary,
            modifier = Modifier.padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
        )
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SelectChip(
                label = if (hasBeatAtPlayhead) "Remove beat" else "+ Beat",
                selected = hasBeatAtPlayhead,
                onClick = { if (insideClip) ed.toggleBeatMarker() },
                tag = "beats_toggle_chip",
            )
            SelectChip(
                label = if (ed.detectingBeats) "Detecting…" else "Auto detect",
                selected = ed.detectingBeats,
                onClick = { if (!ed.detectingBeats) ed.autoDetectBeats() },
                tag = "beats_auto_detect_chip",
            )
            if (c.beatMarkers.isNotEmpty()) {
                SelectChip(
                    label = "Clear all",
                    selected = false,
                    onClick = { ed.clearBeatMarkers() },
                    tag = "beats_clear_all_chip",
                )
            }
        }
        if (c.beatMarkers.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = FcSize.PanelPadding, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                c.beatMarkers.forEachIndexed { idx, marker ->
                    val atThisBeat = abs(marker - rel) <= tol
                    SelectChip(
                        label = TimelineMath.clock(marker),
                        selected = atThisBeat,
                        onClick = { ed.seek(c.start + marker, draft = false) },
                        tag = "beats_marker_chip_$idx",
                    )
                }
            }
        }
        Spacer(Modifier.height(14.dp))
    }
}

@Composable
fun SfxPanel(
    ed: EditorController,
    close: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var category by remember { mutableStateOf(BuiltInSfxCatalog.CATEGORIES.first()) }
    var previewingId by remember { mutableStateOf<String?>(null) }
    var activePlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    val scope = rememberCoroutineScope()

    fun stopPreview() {
        runCatching {
            activePlayer?.stop()
        }
        runCatching {
            activePlayer?.release()
        }
        activePlayer = null
        previewingId = null
    }

    DisposableEffect(Unit) {
        onDispose { stopPreview() }
    }

    fun togglePreview(sfxId: String) {
        if (previewingId == sfxId) {
            stopPreview()
            return
        }
        stopPreview()
        previewingId = sfxId
        scope.launch {
            val wavFile = withContext(Dispatchers.IO) {
                runCatching {
                    BuiltInSfxCatalog.ensureSfxWav(sfxId, File(ed.project.mediaDir, "sfx"))
                }.getOrNull()
            }
            if (wavFile == null || previewingId != sfxId) {
                if (previewingId == sfxId) previewingId = null
                return@launch
            }
            val mp = runCatching {
                MediaPlayer().apply {
                    setDataSource(wavFile.absolutePath)
                    prepare()
                    setOnCompletionListener { finished ->
                        if (activePlayer === finished) {
                            activePlayer = null
                            previewingId = null
                        }
                        runCatching { finished.release() }
                    }
                    start()
                }
            }.getOrNull()
            if (mp == null) {
                previewingId = null
            } else {
                activePlayer = mp
            }
        }
    }

    val itemsList = remember(category) {
        if (category == "All") BuiltInSfxCatalog.ALL
        else BuiltInSfxCatalog.ALL.filter { it.category == category }
    }

    ToolPanel(
        title = "Sound FX",
        onClose = {
            stopPreview()
            close()
        },
        modifier = modifier,
        tag = "sfx_panel",
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = FcSize.PanelPadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (cat in BuiltInSfxCatalog.CATEGORIES) {
                SelectChip(
                    label = cat,
                    selected = category == cat,
                    onClick = { category = cat },
                    tag = "sfx_cat_${cat.lowercase().replace(" ", "_").replace("&", "and")}",
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        LazyColumn(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 240.dp)
                .padding(horizontal = FcSize.PanelPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(itemsList, key = { it.id }) { def ->
                val isPlaying = previewingId == def.id
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Fc.Raised)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(if (isPlaying) Fc.Accent else Fc.PillButton)
                            .clickable(role = Role.Button) { togglePreview(def.id) }
                            .testTag("sfx_preview_${def.id}")
                            .semantics {
                                contentDescription = if (isPlaying) "Stop ${def.name}" else "Preview ${def.name}"
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        GlyphIcon(
                            glyph = if (isPlaying) Glyphs.Pause else Glyphs.Play,
                            tint = Color.White,
                            size = 18.dp,
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = def.name,
                            style = FcType.Label,
                            color = Fc.Title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${def.category} • ${def.durationMs} ms",
                            style = FcType.Caption,
                            color = Fc.Detail,
                            maxLines = 1,
                        )
                    }
                    Box(
                        Modifier
                            .height(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Fc.Accent)
                            .clickable(role = Role.Button) {
                                stopPreview()
                                ed.addBuiltInSfx(def.id)
                            }
                            .testTag("sfx_add_${def.id}")
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Add", style = FcType.Label, color = Color.White)
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
fun VoiceFxPanel(
    ed: EditorController,
    c: ClipInfo,
    close: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var fx by remember(c.id, c.audioEffect) { mutableStateOf(c.audioEffect) }
    var bass by remember(c.id, c.audioEffect.bassDb) { mutableDoubleStateOf(c.audioEffect.bassDb) }
    var mid by remember(c.id, c.audioEffect.midDb) { mutableDoubleStateOf(c.audioEffect.midDb) }
    var treble by remember(c.id, c.audioEffect.trebleDb) { mutableDoubleStateOf(c.audioEffect.trebleDb) }

    fun push(next: AudioEqSettings, merge: Boolean) {
        fx = next
        ed.setAudioEffect(next, merge = merge)
    }

    fun formatDb(db: Double): String {
        val r = (db * 2.0).roundToInt() / 2.0
        return when {
            abs(r) < 0.1 -> "0 dB"
            r > 0 -> "+%.1f dB".format(r)
            else -> "%.1f dB".format(r)
        }
    }

    ToolPanel(
        title = "Voice FX & EQ",
        onClose = close,
        modifier = modifier,
        tag = "voice_fx_panel",
        actions = {
            PanelAction(
                LucideIcons.CopyCheck.glyph(),
                "Apply to all",
                { ed.setAudioEffect(fx, merge = false, all = true) },
                tag = "voice_fx_apply_to_all",
            )
            PanelAction(
                LucideIcons.Undo2.glyph(),
                "Reset Voice FX",
                {
                    bass = 0.0
                    mid = 0.0
                    treble = 0.0
                    push(AudioEqSettings(), merge = false)
                },
                enabled = fx.isActive,
                tag = "voice_fx_reset",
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
            for (preset in VoiceEffectPreset.entries) {
                SelectChip(
                    label = preset.label,
                    selected = fx.preset == preset,
                    onClick = { push(fx.copy(preset = preset), merge = false) },
                    tag = "voice_fx_preset_${preset.name.lowercase()}",
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = Fc.Divider, thickness = 1.dp)
        Spacer(Modifier.height(8.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 216.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            SliderRow("Bass (160 Hz)", formatDb(bass)) {
                FcSlider(
                    fraction = ((bass + 12.0) / 24.0).toFloat().coerceIn(0f, 1f),
                    onChange = { f ->
                        bass = ((f * 24.0 - 12.0) * 2.0).roundToInt() / 2.0
                        push(fx.copy(bassDb = bass), merge = true)
                    },
                    snapTo = 0.5f,
                    ticks = listOf(0.5f),
                    description = "Bass EQ",
                    tag = "voice_fx_bass_slider",
                )
            }
            Spacer(Modifier.height(6.dp))
            SliderRow("Mid (1.1 kHz)", formatDb(mid)) {
                FcSlider(
                    fraction = ((mid + 12.0) / 24.0).toFloat().coerceIn(0f, 1f),
                    onChange = { f ->
                        mid = ((f * 24.0 - 12.0) * 2.0).roundToInt() / 2.0
                        push(fx.copy(midDb = mid), merge = true)
                    },
                    snapTo = 0.5f,
                    ticks = listOf(0.5f),
                    description = "Mid EQ",
                    tag = "voice_fx_mid_slider",
                )
            }
            Spacer(Modifier.height(6.dp))
            SliderRow("Treble (5.2 kHz)", formatDb(treble)) {
                FcSlider(
                    fraction = ((treble + 12.0) / 24.0).toFloat().coerceIn(0f, 1f),
                    onChange = { f ->
                        treble = ((f * 24.0 - 12.0) * 2.0).roundToInt() / 2.0
                        push(fx.copy(trebleDb = treble), merge = true)
                    },
                    snapTo = 0.5f,
                    ticks = listOf(0.5f),
                    description = "Treble EQ",
                    tag = "voice_fx_treble_slider",
                )
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}
