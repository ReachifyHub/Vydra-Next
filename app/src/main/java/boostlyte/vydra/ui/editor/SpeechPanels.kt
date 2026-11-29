package boostlyte.vydra.ui.editor

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import boostlyte.vydra.cloud.CatalogVoice
import boostlyte.vydra.cloud.SupabaseService
import boostlyte.vydra.cloud.VoiceCatalogResult
import boostlyte.vydra.cloud.VoicePreviewResult
import boostlyte.vydra.core.CaptionAnimStyle
import boostlyte.vydra.core.CaptionLook
import boostlyte.vydra.core.CaptionPosition
import boostlyte.vydra.core.SpeechSettings
import boostlyte.vydra.core.WavParser
import boostlyte.vydra.ui.DialogButton
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcSize
import boostlyte.vydra.ui.FcSlider
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.Inter
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.PanelAction
import boostlyte.vydra.ui.PrimaryButton
import boostlyte.vydra.ui.SelectChip
import boostlyte.vydra.ui.SliderRow
import boostlyte.vydra.ui.ToolPanel
import boostlyte.vydra.ui.glyph
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Languages captions can be made in (Whisper knows many more; these are the common ones). */
private val LANGUAGES = listOf(
    "auto" to "Detect", "en" to "English", "es" to "Spanish", "fr" to "French", "de" to "German", "it" to "Italian",
    "pt" to "Portuguese", "nl" to "Dutch", "pl" to "Polish", "tr" to "Turkish", "ru" to "Russian", "uk" to "Ukrainian",
    "ar" to "Arabic", "hi" to "Hindi", "ja" to "Japanese", "ko" to "Korean", "zh" to "Chinese",
)

private fun prefs(ctx: Context) = ctx.getSharedPreferences("speech", Context.MODE_PRIVATE)

/** Captions: generated online from the timeline voiceover using Auto Assemble credits, then styled. */
@Composable
fun CaptionsPanel(ed: EditorController, close: () -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var language by remember { mutableStateOf(prefs(ctx).getString("language", "auto") ?: "auto") }
    val running = ed.captionProgress
    val has = ed.timeline?.captions?.isNotEmpty() == true
    val autoCredits = ed.autoAssembleCreditsRemaining
    var look by remember { mutableStateOf<CaptionLook?>(null) }
    LaunchedEffect(ed.timeline?.revision, has) { look = if (has) ed.captionLook() else null }
    fun go() {
        prefs(ctx).edit().putString("language", language).apply()
        ed.clearCaptionError()
        ed.makeCaptions(language)
    }
    ToolPanel(
        "Captions", close, modifier, tag = "captions_panel",
        actions = { PanelAction(LucideIcons.Trash2.glyph(), "Delete all captions", { ed.deleteCaptions() }, enabled = has && running == null, tag = "captions_delete_all_button") },
    ) {
        val pad = Modifier.padding(horizontal = FcSize.PanelPadding)
        Column(Modifier.fillMaxWidth()) {
            if (running != null) {
                Column(pad) { ProgressBlock("Stop", tag = "captions_stop_button") { ed.cancelCaptions() } }
            } else {
                Text("Spoken language", style = FcType.Label, color = Fc.Secondary, modifier = pad)
                Spacer(Modifier.height(8.dp))
                ChipRow {
                    for ((id, name) in LANGUAGES) SelectChip(name, language == id, {
                        language = id
                        ed.clearCaptionError()
                    }, tag = "captions_language_$id")
                }
                Spacer(Modifier.height(16.dp))
                PrimaryButton(if (has) "Make captions again" else "Make captions", { go() }, modifier = pad, tag = "captions_make_button")
                Spacer(Modifier.height(8.dp))
                if (ed.isSignedIn && autoCredits != null) {
                    Text(
                        "Auto Assemble Credits: ${SupabaseService.formatCredits(autoCredits)}",
                        style = FcType.Caption,
                        color = Fc.Secondary,
                        modifier = pad.testTag("captions_auto_assemble_credits"),
                    )
                    Spacer(Modifier.height(4.dp))
                } else if (!ed.isSignedIn) {
                    Text(
                        "Sign in from Settings to generate captions.",
                        style = FcType.Caption,
                        color = Fc.Detail,
                        modifier = pad,
                    )
                    Spacer(Modifier.height(4.dp))
                }
                Text(
                    "Uses 100 Auto Assemble Credits per started minute of audio when Vydra generates the voiceover timing needed to build your video automatically.",
                    style = FcType.BodySmall,
                    color = Fc.Detail,
                    modifier = pad,
                )
                ed.captionError?.let { err ->
                    Spacer(Modifier.height(10.dp))
                    Text(
                        err,
                        style = FcType.BodySmall,
                        color = Fc.Negative,
                        modifier = pad.testTag("captions_status_message"),
                    )
                    if (ed.captionNeedsBuyCredit) {
                        Spacer(Modifier.height(8.dp))
                        Row(pad.fillMaxWidth()) {
                            DialogButton(
                                text = "Buy credit",
                                onClick = { ed.openBuyCredit() },
                                filled = true,
                                tag = "captions_buy_credit_button",
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        val l = look
        if (has && l != null && running == null) {
            HorizontalDivider(color = Fc.Divider, thickness = 1.dp)
            Spacer(Modifier.height(12.dp))
            SliderRow("Size", "${(l.scale * 100).roundToInt()}%") {
                FcSlider(
                    fraction = ((l.scale - 0.5) / 1.5).toFloat(),
                    onChange = { f ->
                        val v = l.copy(scale = Math.round((0.5 + f * 1.5) * 20) / 20.0)
                        look = v
                        ed.setCaptionLook(v, merge = true)
                    },
                    snapTo = (0.5f / 1.5f),
                    description = "Caption size",
                    tag = "captions_size_slider",
                )
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = FcSize.PanelPadding, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((p, name) in listOf(CaptionPosition.TOP to "Top", CaptionPosition.MIDDLE to "Middle", CaptionPosition.BOTTOM to "Bottom")) {
                    SelectChip(name, l.position == p, {
                        val v = l.copy(position = p)
                        look = v
                        ed.setCaptionLook(v, merge = false)
                    }, tag = "captions_position_${name.lowercase()}")
                }
                SelectChip("Box", l.background, {
                    val v = l.copy(background = !l.background)
                    look = v
                    ed.setCaptionLook(v, merge = false)
                }, tag = "captions_box_chip")
            }
            Spacer(Modifier.height(6.dp))
            Text("Animation", style = FcType.Label, color = Fc.Secondary, modifier = pad)
            Spacer(Modifier.height(8.dp))
            ChipRow {
                for ((style, name) in listOf(
                    CaptionAnimStyle.NONE to "Classic",
                    CaptionAnimStyle.WORD_HIGHLIGHT to "Highlight",
                    CaptionAnimStyle.WORD_POP to "Pop",
                    CaptionAnimStyle.KARAOKE_BOX to "Word box",
                    CaptionAnimStyle.FADE_UP to "Fade up",
                    CaptionAnimStyle.TYPEWRITER to "Reveal",
                )) {
                    SelectChip(
                        label = name,
                        selected = l.style == style,
                        onClick = {
                            val v = l.copy(style = style)
                            look = v
                            ed.setCaptionLook(v, merge = false)
                        },
                        tag = "captions_style_${style.name.lowercase()}",
                    )
                }
            }
            if (l.style != CaptionAnimStyle.NONE) {
                Spacer(Modifier.height(10.dp))
                Text("Highlight color", style = FcType.Caption, color = Fc.Secondary, modifier = pad)
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = FcSize.PanelPadding),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for ((name, col) in listOf(
                        "yellow" to 0xFFFFD60Au,
                        "orange" to 0xFFFD6C32u,
                        "cyan" to 0xFF38BDF8u,
                        "lime" to 0xFF4ADE80u,
                        "rose" to 0xFFFB7185u,
                        "white" to 0xFFFFFFFFu,
                    )) {
                        val isSelected = l.highlightColor == col
                        Box(
                            Modifier
                                .size(48.dp)
                                .padding(7.dp)
                                .clip(CircleShape)
                                .background(Color(col.toInt()))
                                .border(if (isSelected) 2.5.dp else 1.dp, if (isSelected) Color.White else Fc.Divider, CircleShape)
                                .clickable(role = Role.RadioButton) {
                                    val v = l.copy(highlightColor = col)
                                    look = v
                                    ed.setCaptionLook(v, merge = false)
                                }
                                .testTag("captions_highlight_$name")
                                .semantics {
                                    contentDescription = "Highlight $name"
                                    this.selected = isSelected
                                },
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

/** A row of chips that scrolls sideways under the panel's edges rather than stopping at its padding. */
@Composable
private fun ChipRow(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = FcSize.PanelPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
private fun ProgressBlock(button: String, tag: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(
            color = Fc.Accent,
            strokeWidth = 2.5.dp,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            "Generating",
            style = FcType.Label,
            color = Fc.Body,
            modifier = Modifier.weight(1f).testTag("captions_generating_label"),
        )
        Box(Modifier.testTag(tag)) { DialogButton(button, onClick, filled = false) }
    }
}

/** Plays voice preview audio files (cached from Supabase Storage or generated via voice-preview). */
private class VoicePreviewPlayer {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var player: MediaPlayer? = null
    private var audioTrack: AudioTrack? = null
    private var playThread: Thread? = null
    private var sessionToken = 0L

    @Volatile
    private var stopped = false

    fun play(file: File, onFinished: () -> Unit, onError: (String) -> Unit) {
        val token: Long
        stop()
        synchronized(lock) {
            sessionToken += 1L
            token = sessionToken
            stopped = false
        }

        if (!file.isFile || file.length() == 0L) {
            deleteIfPreviewCache(file)
            mainHandler.post {
                onFinished()
                onError("Voice preview audio file is empty.")
            }
            return
        }

        if (WavParser.isWaveFile(file)) {
            playWaveFile(file, token, onFinished, onError)
        } else {
            playWithMediaPlayer(file, token, onFinished, onError)
        }
    }

    private fun playWaveFile(
        file: File,
        token: Long,
        onFinished: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val thread = Thread(
            {
                var track: AudioTrack? = null
                try {
                    val bytes = file.readBytes()
                    if (stopped || isStale(token)) return@Thread
                    val decoded = WavParser.decodeToStereoFloat(bytes)
                    if (decoded == null) {
                        val meta = runCatching { WavParser.parseMetadata(file) }.getOrNull()
                        if (meta != null && !WavParser.isUncompressedPcm(meta)) {
                            // Compressed WAV (e.g. ADPCM): fall back to MediaPlayer on main thread.
                            mainHandler.post {
                                if (!stopped && !isStale(token)) {
                                    playWithMediaPlayer(file, token, onFinished, onError)
                                }
                            }
                        } else {
                            deleteIfPreviewCache(file)
                            postError(token, onFinished, onError, "Could not decode voice preview audio.")
                        }
                        return@Thread
                    }

                    val (sampleRate, stereo) = decoded
                    val totalFrames = stereo.size / 2
                    if (totalFrames <= 0) {
                        deleteIfPreviewCache(file)
                        postError(token, onFinished, onError, "Voice preview contained no audio frames.")
                        return@Thread
                    }

                    val pcm = ShortArray(stereo.size) { idx ->
                        (stereo[idx].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    }
                    val minBufBytes = AudioTrack.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT,
                    ).coerceAtLeast(4096)

                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build(),
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build(),
                        )
                        .setBufferSizeInBytes(minBufBytes * 2)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()

                    synchronized(lock) {
                        if (stopped || isStale(token)) {
                            runCatching { track.release() }
                            return@Thread
                        }
                        audioTrack = track
                    }

                    track.play()
                    var offset = 0
                    while (!stopped && !isStale(token) && offset < pcm.size) {
                        val count = minOf(4096, pcm.size - offset)
                        val written = track.write(pcm, offset, count)
                        if (written <= 0) break
                        offset += written
                    }

                    if (!stopped && !isStale(token)) {
                        val durationMs = ((totalFrames * 1000L) / sampleRate.coerceAtLeast(8000)) + 400L
                        val deadline = System.currentTimeMillis() + durationMs
                        while (!stopped && !isStale(token) && System.currentTimeMillis() < deadline) {
                            val head = runCatching { track.playbackHeadPosition }.getOrDefault(totalFrames)
                            if (head >= totalFrames) break
                            try {
                                Thread.sleep(30L)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    }

                    if (!isStale(token)) {
                        mainHandler.post {
                            if (!isStale(token)) onFinished()
                        }
                    }
                } catch (ex: Exception) {
                    if (!stopped && !isStale(token)) {
                        postError(
                            token,
                            onFinished,
                            onError,
                            ex.message ?: "Could not play voice preview.",
                        )
                    }
                } finally {
                    track?.let { t ->
                        runCatching { t.pause() }
                        runCatching { t.flush() }
                        runCatching { t.stop() }
                        runCatching { t.release() }
                    }
                    synchronized(lock) {
                        if (audioTrack === track) audioTrack = null
                        if (playThread === Thread.currentThread()) playThread = null
                    }
                }
            },
            "voice-preview-wav",
        ).apply { isDaemon = true }

        synchronized(lock) { playThread = thread }
        thread.start()
    }

    private fun playWithMediaPlayer(
        file: File,
        token: Long,
        onFinished: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                stop()
                if (!isStale(token)) onFinished()
            }
            mp.setOnErrorListener { _, _, _ ->
                deleteIfPreviewCache(file)
                stop()
                if (!isStale(token)) {
                    onFinished()
                    onError("Could not play voice preview.")
                }
                true
            }
            mp.prepare()
            synchronized(lock) {
                if (stopped || isStale(token)) {
                    runCatching { mp.release() }
                    return
                }
                player = mp
            }
            mp.start()
        } catch (ex: Exception) {
            runCatching { mp.release() }
            deleteIfPreviewCache(file)
            if (!isStale(token)) {
                onFinished()
                onError(ex.message ?: "Could not play voice preview.")
            }
        }
    }

    private fun isStale(token: Long): Boolean = synchronized(lock) { token != sessionToken }

    private fun postError(
        token: Long,
        onFinished: () -> Unit,
        onError: (String) -> Unit,
        message: String,
    ) {
        mainHandler.post {
            if (!isStale(token)) {
                onFinished()
                onError(message)
            }
        }
    }

    private fun deleteIfPreviewCache(file: File) {
        if (file.parentFile?.name == "voice-samples") {
            runCatching { file.delete() }
        }
    }

    fun stop() {
        val p: MediaPlayer?
        val track: AudioTrack?
        val thread: Thread?
        synchronized(lock) {
            stopped = true
            sessionToken += 1L
            p = player
            player = null
            track = audioTrack
            audioTrack = null
            thread = playThread
            playThread = null
        }
        p?.let {
            runCatching { if (it.isPlaying) it.stop() }
            runCatching { it.release() }
        }
        track?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
            runCatching { it.stop() }
        }
        thread?.interrupt()
    }
}

/** Text to speech: what to say, the online voice, its pace and pitch; hear it, then add it. */
@Composable
fun SpeechPanel(ed: EditorController, panel: Panel.Speech, close: () -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember(panel) { mutableStateOf("") }
    var voice by remember(panel) { mutableStateOf(prefs(ctx).getString("voice", "") ?: "") }
    var pace by remember(panel) { mutableStateOf(1.0) }
    var pitch by remember(panel) { mutableStateOf(0) }

    var catalogVoices by remember { mutableStateOf<List<CatalogVoice>>(emptyList()) }
    var loadingVoices by remember { mutableStateOf(true) }
    var voicesError by remember { mutableStateOf<String?>(null) }
    var catalogReloadTick by remember { mutableStateOf(0) }

    var previewBusy by remember { mutableStateOf(false) }
    var previewGenerating by remember { mutableStateOf(false) }
    var playingPreview by remember { mutableStateOf(false) }
    var generatingTts by remember { mutableStateOf(false) }
    var ttsError by remember { mutableStateOf<String?>(null) }
    var insufficientTtsFromServer by remember { mutableStateOf(false) }

    val player = remember { VoicePreviewPlayer() }
    DisposableEffect(Unit) { onDispose { player.stop() } }

    LaunchedEffect(panel) {
        val c = panel.clip ?: return@LaunchedEffect
        ed.speechSettings(c)?.let {
            text = it.text
            voice = it.voice
            pace = it.pace
            pitch = it.pitch
        }
    }

    LaunchedEffect(catalogReloadTick) {
        loadingVoices = true
        voicesError = null
        when (val res = ed.loadVoiceCatalog()) {
            is VoiceCatalogResult.Loaded -> {
                catalogVoices = res.voices
                loadingVoices = false
                if (res.voices.isNotEmpty() && res.voices.none { it.id == voice }) {
                    voice = res.voices.first().id
                }
            }
            is VoiceCatalogResult.Error -> {
                loadingVoices = false
                voicesError = res.message
            }
        }
    }

    val selectedVoice = catalogVoices.firstOrNull { it.id == voice }
    val charCount = text.trim().length
    val ttsCredits = ed.ttsCreditsRemaining
    val insufficientCredits = ttsCredits != null && charCount > ttsCredits

    fun settings() = SpeechSettings(text.trim(), selectedVoice?.id ?: voice, pace, pitch)

    ToolPanel(if (panel.clip == null) "Text to speech" else "Edit speech", close, modifier.imePadding(), tag = "speech_panel") {
        val pad = Modifier.padding(horizontal = FcSize.PanelPadding)
        Column(Modifier.fillMaxWidth()) {
            BasicTextField(
                value = text,
                onValueChange = {
                    if (it.length <= 50_000) {
                        text = it
                        ttsError = null
                        insufficientTtsFromServer = false
                    }
                },
                textStyle = TextStyle(fontFamily = Inter, fontSize = 17.sp, color = Fc.Title),
                cursorBrush = SolidColor(Fc.Title),
                minLines = 3,
                maxLines = 5,
                modifier = pad
                    .fillMaxWidth()
                    .heightIn(min = 88.dp)
                    .border(1.dp, Fc.Divider, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .testTag("speech_text_field"),
                decorationBox = { inner ->
                    if (text.isEmpty()) Text("Type what to say", style = FcType.Label.copy(fontSize = 17.sp), color = Fc.Detail)
                    inner()
                },
            )
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = FcSize.PanelPadding),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Characters: ${SupabaseService.formatCredits(charCount.toLong())}",
                    style = FcType.Caption,
                    color = Fc.Secondary,
                    modifier = Modifier.testTag("speech_character_count"),
                )
                Text(
                    "TTS cost: ${SupabaseService.formatCredits(charCount.toLong())} ${if (charCount == 1) "credit" else "credits"}",
                    style = FcType.Caption,
                    color = if (insufficientCredits) Fc.Negative else Fc.Secondary,
                    modifier = Modifier.testTag("speech_credit_cost"),
                )
            }
            if (ed.isSignedIn && ttsCredits != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "TTS credits remaining: ${SupabaseService.formatCredits(ttsCredits)}",
                    style = FcType.Caption,
                    color = if (insufficientCredits) Fc.Negative else Fc.Detail,
                    modifier = pad.testTag("speech_tts_balance"),
                )
            }
            val showBuyCredit = insufficientCredits || insufficientTtsFromServer
            val notice = when {
                ttsError != null -> ttsError to true
                insufficientCredits -> "Not enough TTS credits (balance: ${SupabaseService.formatCredits(ttsCredits!!)})." to true
                !ed.isSignedIn -> "Sign in from Settings to generate speech." to false
                else -> null
            }
            if (notice != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    notice.first!!,
                    style = FcType.BodySmall,
                    color = if (notice.second) Fc.Negative else Fc.Detail,
                    modifier = pad.testTag("speech_status_message"),
                )
            }
            if (showBuyCredit) {
                Spacer(Modifier.height(8.dp))
                Row(pad.fillMaxWidth()) {
                    DialogButton(
                        text = "Buy credit",
                        onClick = { ed.openBuyCredit() },
                        filled = true,
                        tag = "speech_buy_credit_button",
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Text("Voice", style = FcType.Label, color = Fc.Secondary, modifier = pad)
            Spacer(Modifier.height(8.dp))
            when {
                loadingVoices && catalogVoices.isEmpty() -> {
                    Text("Loading voices…", style = FcType.BodySmall, color = Fc.Detail, modifier = pad)
                }
                voicesError != null && catalogVoices.isEmpty() -> {
                    Row(pad.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(voicesError!!, style = FcType.BodySmall, color = Fc.Negative, modifier = Modifier.weight(1f))
                        SelectChip("Retry", false, { catalogReloadTick++ }, tag = "speech_voices_retry")
                    }
                }
                catalogVoices.isEmpty() -> {
                    Text("No active voices available.", style = FcType.BodySmall, color = Fc.Detail, modifier = pad)
                }
                else -> {
                    ChipRow {
                        for (v in catalogVoices) {
                            SelectChip(
                                label = v.displayName,
                                selected = voice == v.id,
                                onClick = {
                                    voice = v.id
                                    ttsError = null
                                },
                                tag = "speech_voice_${v.id}",
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        SliderRow("Pace", "%.2f×".format(pace)) {
            FcSlider(
                fraction = ((pace - 0.5) / 1.5).toFloat(),
                onChange = { f -> pace = Math.round((0.5 + f * 1.5) * 20) / 20.0 },
                snapTo = 0.5f / 1.5f,
                description = "Pace",
                tag = "speech_pace_slider",
            )
        }
        SliderRow("Pitch", listOf("Lowest", "Low", "Normal", "High", "Highest")[pitch + 2]) {
            FcSlider(
                fraction = (pitch + 2) / 4f,
                onChange = { f -> pitch = (f * 4).roundToInt() - 2 },
                ticks = listOf(0.25f, 0.5f, 0.75f),
                description = "Pitch",
                tag = "speech_pitch_slider",
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = FcSize.PanelPadding, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.testTag("speech_listen_button")) {
                val listenLabel = when {
                    previewBusy && previewGenerating -> "Generating preview…"
                    previewBusy -> "Loading…"
                    playingPreview -> "Stop"
                    else -> "Listen"
                }
                DialogButton(
                    text = listenLabel,
                    onClick = {
                        if (playingPreview) {
                            player.stop()
                            playingPreview = false
                            return@DialogButton
                        }
                        val v = selectedVoice ?: return@DialogButton
                        if (previewBusy || generatingTts) return@DialogButton
                        ttsError = null
                        previewGenerating = v.samplePath.isNullOrBlank()
                        previewBusy = true
                        scope.launch {
                            when (val res = ed.fetchVoicePreview(v)) {
                                is VoicePreviewResult.Ready -> {
                                    previewBusy = false
                                    previewGenerating = false
                                    if (res.generated) {
                                        val newPath = res.samplePath ?: "generated/${v.id}"
                                        catalogVoices = catalogVoices.map { item ->
                                            if (item.id == v.id && item.samplePath.isNullOrBlank()) {
                                                item.copy(samplePath = newPath)
                                            } else {
                                                item
                                            }
                                        }
                                        // Quietly refresh voice_catalog so future previews pick up the stored sample_path
                                        launch {
                                            when (val refreshed = ed.loadVoiceCatalog()) {
                                                is VoiceCatalogResult.Loaded -> catalogVoices = refreshed.voices
                                                is VoiceCatalogResult.Error -> Unit
                                            }
                                        }
                                    }
                                    playingPreview = true
                                    player.play(
                                        file = res.file,
                                        onFinished = { playingPreview = false },
                                        onError = { msg ->
                                            playingPreview = false
                                            ttsError = msg
                                            ed.showMessage(msg)
                                        },
                                    )
                                }
                                is VoicePreviewResult.Error -> {
                                    previewBusy = false
                                    previewGenerating = false
                                    ttsError = res.message
                                    ed.showMessage(res.message)
                                }
                            }
                        }
                    },
                    filled = false,
                    enabled = selectedVoice != null && !previewBusy && !generatingTts,
                )
            }
            PrimaryButton(
                text = when {
                    generatingTts -> "Generating…"
                    panel.clip == null -> "Add"
                    else -> "Save"
                },
                onClick = {
                    val v = selectedVoice ?: return@PrimaryButton
                    if (charCount <= 0 || insufficientCredits || generatingTts) return@PrimaryButton
                    prefs(ctx).edit().putString("voice", v.id).apply()
                    player.stop()
                    playingPreview = false
                    ttsError = null
                    insufficientTtsFromServer = false
                    generatingTts = true
                    scope.launch {
                        when (val outcome = ed.generateAndAddSpeech(panel.clip, settings())) {
                            TtsOutcome.Success -> {
                                generatingTts = false
                                close()
                            }
                            is TtsOutcome.InsufficientCredits -> {
                                generatingTts = false
                                insufficientTtsFromServer = true
                                ttsError = outcome.message
                            }
                            is TtsOutcome.Error -> {
                                generatingTts = false
                                ttsError = outcome.message
                            }
                        }
                    }
                },
                modifier = Modifier.weight(1f),
                enabled = charCount > 0 && selectedVoice != null && !generatingTts && !insufficientCredits,
                tag = "speech_add_button",
            )
        }
    }
}
