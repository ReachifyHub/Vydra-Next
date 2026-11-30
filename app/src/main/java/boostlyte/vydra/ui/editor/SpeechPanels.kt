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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import boostlyte.vydra.cloud.SupabaseService
import boostlyte.vydra.core.CaptionAnimStyle
import boostlyte.vydra.core.CaptionLook
import boostlyte.vydra.core.CaptionPosition
import boostlyte.vydra.core.KokoroAudioPostProcessor
import boostlyte.vydra.core.KokoroModelTier
import boostlyte.vydra.core.KokoroVoice
import boostlyte.vydra.core.OfflineKokoroTts
import boostlyte.vydra.core.SpeechSettings
import boostlyte.vydra.core.WavParser
import boostlyte.vydra.engine.ModelDownloads
import boostlyte.vydra.engine.megabytes
import boostlyte.vydra.engine.userMessage
import boostlyte.vydra.ui.DialogButton
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcIconButton
import boostlyte.vydra.ui.FcSize
import boostlyte.vydra.ui.FcSlider
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.Glyphs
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

/**
 * Seekable, pausable audio preview player for offline Kokoro TTS WAVs & cached clips.
 */
private class VoicePreviewPlayer {
    data class PlaybackUi(
        val active: Boolean = false,
        val playing: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
    )

    var ui by mutableStateOf(PlaybackUi())
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var player: MediaPlayer? = null
    private var audioTrack: AudioTrack? = null
    private var playThread: Thread? = null
    private var sessionToken = 0L

    private var pcmSamples: ShortArray = ShortArray(0)
    private var pcmSampleRate: Int = 48_000
    private var totalFrames: Int = 0
    @Volatile
    private var currentFrame: Int = 0
    @Volatile
    private var seekRequestedFrame: Int = -1
    @Volatile
    private var paused: Boolean = false
    @Volatile
    private var stopped: Boolean = false

    fun loadAndPlay(file: File, onFinished: () -> Unit, onError: (String) -> Unit) {
        val token: Long
        stop()
        synchronized(lock) {
            sessionToken += 1L
            token = sessionToken
            stopped = false
            paused = false
            currentFrame = 0
            seekRequestedFrame = -1
        }

        if (!file.isFile || file.length() == 0L) {
            deleteIfPreviewCache(file)
            mainHandler.post {
                ui = PlaybackUi()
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

    fun togglePauseResume(onError: (String) -> Unit = {}) {
        val hasPcm = synchronized(lock) { pcmSamples.isNotEmpty() && totalFrames > 0 }
        if (hasPcm) {
            val nextPaused = !paused
            paused = nextPaused
            synchronized(lock) {
                runCatching {
                    if (nextPaused) audioTrack?.pause() else audioTrack?.play()
                }
            }
            mainHandler.post {
                ui = ui.copy(playing = !nextPaused)
            }
            return
        }
        val mp = synchronized(lock) { player } ?: return
        runCatching {
            if (mp.isPlaying) {
                mp.pause()
                ui = ui.copy(playing = false, positionMs = mp.currentPosition.toLong())
            } else {
                mp.start()
                ui = ui.copy(playing = true)
            }
        }.onFailure { onError(it.message ?: "Could not toggle playback.") }
    }

    fun seekFraction(fraction: Float) {
        val f = fraction.coerceIn(0f, 1f)
        val hasPcm = synchronized(lock) { pcmSamples.isNotEmpty() && totalFrames > 0 }
        if (hasPcm) {
            val target = (f * totalFrames).roundToInt().coerceIn(0, (totalFrames - 1).coerceAtLeast(0))
            seekRequestedFrame = target
            currentFrame = target
            val durMs = ui.durationMs
            val posMs = (target * 1000L) / pcmSampleRate.coerceAtLeast(8000)
            ui = ui.copy(positionMs = posMs.coerceIn(0L, durMs))
            return
        }
        val mp = synchronized(lock) { player } ?: return
        runCatching {
            val dur = mp.duration.coerceAtLeast(1)
            val targetMs = (f * dur).roundToInt().coerceIn(0, dur)
            mp.seekTo(targetMs)
            ui = ui.copy(positionMs = targetMs.toLong(), durationMs = dur.toLong())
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
                    val frames = stereo.size / 2
                    if (frames <= 0) {
                        deleteIfPreviewCache(file)
                        postError(token, onFinished, onError, "Voice preview contained no audio frames.")
                        return@Thread
                    }

                    val pcm = ShortArray(stereo.size) { idx ->
                        (stereo[idx].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    }
                    val durationMs = (frames * 1000L) / sampleRate.coerceAtLeast(8000)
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
                        pcmSamples = pcm
                        pcmSampleRate = sampleRate
                        totalFrames = frames
                        currentFrame = 0
                        audioTrack = track
                    }

                    mainHandler.post {
                        if (!isStale(token)) {
                            ui = PlaybackUi(active = true, playing = true, positionMs = 0L, durationMs = durationMs)
                        }
                    }

                    track.play()
                    var lastUiTick = 0L
                    while (!stopped && !isStale(token)) {
                        val req = seekRequestedFrame
                        if (req >= 0) {
                            seekRequestedFrame = -1
                            currentFrame = req.coerceIn(0, frames)
                            runCatching {
                                track.pause()
                                track.flush()
                                if (!paused) track.play()
                            }
                        }

                        if (paused) {
                            try {
                                Thread.sleep(40L)
                            } catch (_: InterruptedException) {
                                break
                            }
                            continue
                        }

                        if (currentFrame >= frames) {
                            break
                        }

                        val frameChunk = minOf(1024, frames - currentFrame)
                        val shortStart = currentFrame * 2
                        val shortCount = frameChunk * 2
                        val writtenShorts = track.write(pcm, shortStart, shortCount)
                        if (writtenShorts <= 0) break
                        currentFrame += writtenShorts / 2

                        val now = System.currentTimeMillis()
                        if (now - lastUiTick >= 60L) {
                            lastUiTick = now
                            val posMs = ((currentFrame.toLong() * 1000L) / sampleRate.coerceAtLeast(8000)).coerceIn(0L, durationMs)
                            mainHandler.post {
                                if (!isStale(token) && !stopped) {
                                    ui = PlaybackUi(active = true, playing = !paused, positionMs = posMs, durationMs = durationMs)
                                }
                            }
                        }
                    }

                    if (!stopped && !isStale(token)) {
                        // Allow final buffered audio tail to finish playing cleanly
                        val tailWaitStart = System.currentTimeMillis()
                        while (!stopped && !isStale(token) && System.currentTimeMillis() - tailWaitStart < 350L) {
                            if (seekRequestedFrame >= 0) break
                            try {
                                Thread.sleep(30L)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    }

                    if (!isStale(token)) {
                        mainHandler.post {
                            if (!isStale(token)) {
                                ui = PlaybackUi(active = false, playing = false, positionMs = 0L, durationMs = durationMs)
                                onFinished()
                            }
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
                        if (isStale(token) || stopped) {
                            pcmSamples = ShortArray(0)
                            totalFrames = 0
                        }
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
            val durMs = mp.duration.coerceAtLeast(0).toLong()
            synchronized(lock) {
                if (stopped || isStale(token)) {
                    runCatching { mp.release() }
                    return
                }
                player = mp
            }
            ui = PlaybackUi(active = true, playing = true, positionMs = 0L, durationMs = durMs)
            mp.start()
        } catch (ex: Exception) {
            runCatching { mp.release() }
            deleteIfPreviewCache(file)
            if (!isStale(token)) {
                ui = PlaybackUi()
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
                ui = PlaybackUi()
                onFinished()
                onError(message)
            }
        }
    }

    private fun deleteIfPreviewCache(file: File) {
        val dirName = file.parentFile?.name
        if (dirName == "voice-samples" || dirName == "kokoro-previews") {
            runCatching { file.delete() }
        }
    }

    fun stop() {
        val p: MediaPlayer?
        val track: AudioTrack?
        val thread: Thread?
        synchronized(lock) {
            stopped = true
            paused = false
            sessionToken += 1L
            p = player
            player = null
            track = audioTrack
            audioTrack = null
            thread = playThread
            playThread = null
            pcmSamples = ShortArray(0)
            totalFrames = 0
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
        ui = PlaybackUi()
    }
}

private data class PreparedPreviewSignature(
    val tierId: String,
    val text: String,
    val voiceId: String,
    val pace: Double,
    val pitch: Int,
)

private data class PreparedPreviewAudio(
    val signature: PreparedPreviewSignature,
    val file: File,
    val durationMs: Long,
    val voiceName: String,
    val isFullScript: Boolean,
)

private fun formatPreviewTime(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(m, s)
}

/** Text to speech: 100% offline Kokoro TTS with Fast + Studio Pro models, mandatory chunking, and interactive preview. */
@Composable
fun SpeechPanel(ed: EditorController, panel: Panel.Speech, close: () -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedTier by remember(panel) {
        mutableStateOf(
            KokoroModelTier.fromId(
                prefs(ctx).getString("kokoro_model_id", KokoroModelTier.FAST.id),
            ),
        )
    }
    val voices = remember(selectedTier) { ed.offlineVoices(selectedTier) }

    var text by remember(panel) { mutableStateOf("") }
    var voice by remember(panel) {
        mutableStateOf(
            prefs(ctx).getString("kokoro_voice_${selectedTier.id}", OfflineKokoroTts.defaultVoiceFor(selectedTier).id)
                ?: OfflineKokoroTts.defaultVoiceFor(selectedTier).id,
        )
    }
    var pace by remember(panel) { mutableStateOf(1.0) }
    var pitch by remember(panel) { mutableStateOf(0) }

    var refreshTick by remember { mutableIntStateOf(0) }
    var installedByTier by remember { mutableStateOf<Map<KokoroModelTier, Boolean>>(emptyMap()) }
    LaunchedEffect(refreshTick, ModelDownloads.state) {
        installedByTier = withContext(Dispatchers.IO) {
            KokoroModelTier.entries.associateWith { ed.isKokoroInstalled(it) }
        }
    }
    val tierInstalled = installedByTier[selectedTier] == true

    var previewBusy by remember { mutableStateOf(false) }
    var generatingTts by remember { mutableStateOf(false) }
    var chunkDone by remember { mutableIntStateOf(0) }
    var chunkTotal by remember { mutableIntStateOf(0) }
    var ttsError by remember { mutableStateOf<String?>(null) }
    var preparedPreview by remember { mutableStateOf<PreparedPreviewAudio?>(null) }

    val player = remember { VoicePreviewPlayer() }
    DisposableEffect(Unit) { onDispose { player.stop() } }

    LaunchedEffect(panel) {
        val c = panel.clip ?: return@LaunchedEffect
        ed.speechSettings(c)?.let {
            text = it.text
            voice = OfflineKokoroTts.findVoice(it.voice, selectedTier).id
            pace = it.pace
            pitch = it.pitch
        }
    }

    val selectedVoice: KokoroVoice = remember(voice, voices, selectedTier) {
        OfflineKokoroTts.findVoice(voice, selectedTier)
    }
    val charCount = text.trim().length
    val plannedChunks = remember(text) {
        if (text.isBlank()) emptyList() else KokoroAudioPostProcessor.splitTextIntoChunks(text)
    }
    val currentSignature = remember(selectedTier, text, selectedVoice.id, pace, pitch) {
        PreparedPreviewSignature(
            tierId = selectedTier.id,
            text = text.trim(),
            voiceId = selectedVoice.id,
            pace = pace,
            pitch = pitch,
        )
    }
    val matchingPreview = preparedPreview?.takeIf { it.signature == currentSignature && it.file.isFile }
    val playbackUi = player.ui
    val dlState = ModelDownloads.state?.takeIf { it.id == selectedTier.id }
    val otherDlBusy = ModelDownloads.busy && dlState == null

    fun settings() = SpeechSettings(text.trim(), selectedVoice.id, pace, pitch)

    ToolPanel(
        title = if (panel.clip == null) "Text to speech" else "Edit speech",
        onClose = close,
        modifier = modifier.imePadding(),
        tag = "speech_panel",
    ) {
        val pad = Modifier.padding(horizontal = FcSize.PanelPadding)
        Column(Modifier.fillMaxWidth()) {
            Text("Voice model", style = FcType.Label, color = Fc.Secondary, modifier = pad)
            Spacer(Modifier.height(6.dp))
            ChipRow {
                for (tier in KokoroModelTier.entries) {
                    val ready = installedByTier[tier] == true
                    val chipText = if (ready) "${tier.label} ✓" else tier.label
                    SelectChip(
                        label = chipText,
                        selected = selectedTier == tier,
                        onClick = {
                            if (selectedTier != tier) {
                                player.stop()
                                selectedTier = tier
                                prefs(ctx).edit().putString("kokoro_model_id", tier.id).apply()
                                val savedVoice = prefs(ctx).getString("kokoro_voice_${tier.id}", null)
                                voice = OfflineKokoroTts.findVoice(savedVoice ?: selectedVoice.id, tier).id
                                ttsError = null
                            }
                        },
                        tag = "speech_model_${tier.name.lowercase()}",
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                selectedTier.subtitle,
                style = FcType.Caption,
                color = Fc.Detail,
                modifier = pad.testTag("speech_model_subtitle"),
            )
            Spacer(Modifier.height(10.dp))

            if (!tierInstalled) {
                KokoroDownloadCard(
                    tier = selectedTier,
                    dlState = dlState,
                    otherDlBusy = otherDlBusy,
                    onDownload = {
                        ttsError = null
                        ed.startKokoroDownload(selectedTier) { refreshTick++ }
                    },
                    onCancel = { ed.cancelKokoroDownload() },
                    modifier = pad,
                )
                Spacer(Modifier.height(12.dp))
            }

            BasicTextField(
                value = text,
                onValueChange = {
                    if (it.length <= 50_000) {
                        text = it
                        ttsError = null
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
                    "Characters: ${SupabaseService.formatCredits(charCount.toLong())}" +
                        if (plannedChunks.isNotEmpty()) " • ${plannedChunks.size} ${if (plannedChunks.size == 1) "chunk" else "chunks"}" else "",
                    style = FcType.Caption,
                    color = Fc.Secondary,
                    modifier = Modifier.testTag("speech_character_count"),
                )
                Text(
                    "Auto-chunked • 100% Offline",
                    style = FcType.Caption,
                    color = Fc.AccentLight,
                    modifier = Modifier.testTag("speech_offline_badge"),
                )
            }

            if (ttsError != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    ttsError!!,
                    style = FcType.BodySmall,
                    color = Fc.Negative,
                    modifier = pad.testTag("speech_status_message"),
                )
            }

            if (generatingTts || previewBusy) {
                Spacer(Modifier.height(10.dp))
                val frac = if (chunkTotal > 0) (chunkDone.toFloat() / chunkTotal.toFloat()).coerceIn(0.05f, 1f) else 0.1f
                Column(pad.fillMaxWidth()) {
                    LinearProgressIndicator(
                        progress = { frac },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                        color = Fc.Accent,
                        trackColor = Fc.Divider,
                    )
                    Spacer(Modifier.height(4.dp))
                    val progLabel = if (chunkTotal > 1) {
                        "Synthesizing chunk $chunkDone / $chunkTotal…"
                    } else {
                        "Synthesizing offline voiceover…"
                    }
                    Text(progLabel, style = FcType.Caption, color = Fc.Secondary)
                }
            }

            if (matchingPreview != null || playbackUi.active) {
                Spacer(Modifier.height(10.dp))
                PreviewPlayerCard(
                    preview = matchingPreview,
                    playbackUi = playbackUi,
                    onTogglePlay = {
                        if (playbackUi.active) {
                            player.togglePauseResume { msg -> ttsError = msg }
                        } else if (matchingPreview != null) {
                            player.loadAndPlay(
                                file = matchingPreview.file,
                                onFinished = {},
                                onError = { msg ->
                                    ttsError = msg
                                    ed.showMessage(msg)
                                },
                            )
                        }
                    },
                    onSeek = { frac -> player.seekFraction(frac) },
                    onStop = { player.stop() },
                    modifier = pad,
                )
            }

            Spacer(Modifier.height(14.dp))
            Text("Voice (${voices.size})", style = FcType.Label, color = Fc.Secondary, modifier = pad)
            Spacer(Modifier.height(8.dp))
            ChipRow {
                for (v in voices) {
                    SelectChip(
                        label = v.chipLabel,
                        selected = selectedVoice.id == v.id,
                        onClick = {
                            if (voice != v.id) {
                                player.stop()
                                voice = v.id
                                ttsError = null
                            }
                        },
                        tag = "speech_voice_${v.id}",
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "${selectedVoice.displayName} • ${selectedVoice.accent} — ${selectedVoice.description}",
                style = FcType.Caption,
                color = Fc.Detail,
                modifier = pad.testTag("speech_voice_description"),
            )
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
                    previewBusy -> "Generating…"
                    playbackUi.playing -> "Pause"
                    playbackUi.active -> "Resume"
                    matchingPreview != null -> "Replay"
                    charCount > 0 -> "Preview"
                    else -> "Sample"
                }
                DialogButton(
                    text = listenLabel,
                    onClick = {
                        if (playbackUi.active) {
                            player.togglePauseResume { msg -> ttsError = msg }
                            return@DialogButton
                        }
                        if (matchingPreview != null) {
                            player.loadAndPlay(
                                file = matchingPreview.file,
                                onFinished = {},
                                onError = { msg ->
                                    ttsError = msg
                                    ed.showMessage(msg)
                                },
                            )
                            return@DialogButton
                        }
                        if (!tierInstalled) {
                            ttsError = "Download ${selectedTier.label} above first."
                            return@DialogButton
                        }
                        if (previewBusy || generatingTts) return@DialogButton
                        ttsError = null
                        chunkDone = 0
                        chunkTotal = plannedChunks.size.coerceAtLeast(1)
                        previewBusy = true
                        val sig = currentSignature
                        val isFull = charCount > 0
                        val voiceObj = selectedVoice
                        val tier = selectedTier
                        scope.launch {
                            val res = ed.generateOfflineVoicePreview(
                                voice = voiceObj,
                                sampleText = text,
                                pace = pace,
                                pitch = pitch,
                                tier = tier,
                                onChunkProgress = { done, total ->
                                    chunkDone = done
                                    chunkTotal = total
                                },
                            )
                            previewBusy = false
                            res.fold(
                                onSuccess = { file ->
                                    val durMs = withContext(Dispatchers.IO) {
                                        val meta = runCatching { WavParser.parseMetadata(file) }.getOrNull()
                                        ((meta?.durationSec ?: 0.0) * 1000.0).toLong().coerceAtLeast(500L)
                                    }
                                    preparedPreview = PreparedPreviewAudio(
                                        signature = sig,
                                        file = file,
                                        durationMs = durMs,
                                        voiceName = voiceObj.displayName,
                                        isFullScript = isFull,
                                    )
                                    player.loadAndPlay(
                                        file = file,
                                        onFinished = {},
                                        onError = { msg ->
                                            ttsError = msg
                                            ed.showMessage(msg)
                                        },
                                    )
                                },
                                onFailure = { ex ->
                                    val msg = ex.userMessage
                                    ttsError = msg
                                    ed.showMessage(msg)
                                },
                            )
                        }
                    },
                    filled = false,
                    enabled = tierInstalled && !previewBusy && !generatingTts,
                )
            }
            PrimaryButton(
                text = when {
                    generatingTts -> "Adding…"
                    !tierInstalled -> "Download model (${selectedTier.approxMb} MB)"
                    panel.clip == null && matchingPreview?.isFullScript == true -> "Add previewed audio"
                    panel.clip == null -> "Add"
                    else -> "Save"
                },
                onClick = {
                    if (!tierInstalled) {
                        ed.startKokoroDownload(selectedTier) { refreshTick++ }
                        return@PrimaryButton
                    }
                    if (charCount <= 0 || generatingTts || previewBusy) return@PrimaryButton
                    prefs(ctx).edit()
                        .putString("kokoro_model_id", selectedTier.id)
                        .putString("kokoro_voice_${selectedTier.id}", selectedVoice.id)
                        .apply()
                    player.stop()
                    ttsError = null
                    chunkDone = 0
                    chunkTotal = plannedChunks.size.coerceAtLeast(1)
                    generatingTts = true
                    val reusableFile = matchingPreview?.takeIf { it.isFullScript }?.file
                    scope.launch {
                        when (
                            val outcome = ed.generateAndAddSpeech(
                                clip = panel.clip,
                                st = settings(),
                                tier = selectedTier,
                                cachedPreviewWav = reusableFile,
                                onChunkProgress = { done, total ->
                                    chunkDone = done
                                    chunkTotal = total
                                },
                            )
                        ) {
                            TtsOutcome.Success -> {
                                generatingTts = false
                                close()
                            }
                            is TtsOutcome.InsufficientCredits -> {
                                generatingTts = false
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
                enabled = if (!tierInstalled) dlState == null && !otherDlBusy else charCount > 0 && !generatingTts && !previewBusy,
                tag = "speech_add_button",
            )
        }
    }
}

@Composable
private fun PreviewPlayerCard(
    preview: PreparedPreviewAudio?,
    playbackUi: VoicePreviewPlayer.PlaybackUi,
    onTogglePlay: () -> Unit,
    onSeek: (Float) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val totalMs = playbackUi.durationMs.takeIf { it > 0L } ?: preview?.durationMs ?: 0L
    val posMs = if (playbackUi.active) playbackUi.positionMs.coerceIn(0L, totalMs.coerceAtLeast(1L)) else 0L
    val frac = if (totalMs > 0L) (posMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f) else 0f

    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Fc.Layer1)
            .border(1.dp, Fc.Divider, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("speech_preview_player_card"),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FcIconButton(
                glyph = if (playbackUi.playing) Glyphs.Pause else Glyphs.Play,
                description = if (playbackUi.playing) "Pause preview" else "Play preview",
                onClick = onTogglePlay,
                size = 48.dp,
                iconSize = 18.dp,
                tint = Fc.AccentLight,
                modifier = Modifier.testTag("speech_preview_play_pause"),
            )
            Column(Modifier.weight(1f)) {
                val title = when {
                    preview?.isFullScript == true -> "Script preview ready • ${preview.voiceName}"
                    preview != null -> "Voice sample • ${preview.voiceName}"
                    else -> "Playing preview"
                }
                Text(title, style = FcType.Caption, color = Fc.Title)
                Spacer(Modifier.height(2.dp))
                FcSlider(
                    fraction = frac,
                    onChange = onSeek,
                    description = "Seek preview",
                    tag = "speech_preview_scrubber",
                )
            }
            Text(
                "${formatPreviewTime(posMs)} / ${formatPreviewTime(totalMs)}",
                style = FcType.Caption,
                color = Fc.Secondary,
                modifier = Modifier.testTag("speech_preview_timer"),
            )
            if (playbackUi.active) {
                FcIconButton(
                    glyph = LucideIcons.X.glyph(),
                    description = "Stop preview",
                    onClick = onStop,
                    size = 48.dp,
                    iconSize = 16.dp,
                    tint = Fc.Secondary,
                    modifier = Modifier.testTag("speech_preview_stop"),
                )
            }
        }
    }
}

@Composable
private fun KokoroDownloadCard(
    tier: KokoroModelTier,
    dlState: ModelDownloads.State?,
    otherDlBusy: Boolean,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Fc.Layer1)
            .border(1.dp, Fc.Divider, RoundedCornerShape(14.dp))
            .padding(14.dp)
            .testTag("speech_kokoro_download_card"),
    ) {
        Text("Download ${tier.label}", style = FcType.Label, color = Fc.Title)
        Spacer(Modifier.height(4.dp))
        Text(
            if (tier == KokoroModelTier.QUALITY) {
                "One-time ~349 MB download • Full-precision Kokoro v1.0, 28 studio voices & English lexicons • 100% offline"
            } else {
                "One-time ~103 MB download • 11 fast English voices • Memory-safe on 2GB RAM phones • 100% offline"
            },
            style = FcType.BodySmall,
            color = Fc.Secondary,
        )
        Spacer(Modifier.height(10.dp))
        when {
            dlState != null && dlState.error == null -> {
                LinearProgressIndicator(
                    progress = { dlState.fraction },
                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
                    color = Fc.Accent,
                    trackColor = Fc.Divider,
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val statusLabel = dlState.stage ?: "${megabytes(dlState.done)} / ${megabytes(dlState.total)}"
                    Text(statusLabel, style = FcType.Caption, color = Fc.Secondary)
                    DialogButton(
                        text = "Cancel",
                        onClick = onCancel,
                        filled = false,
                        tag = "speech_kokoro_cancel_button",
                    )
                }
            }
            dlState?.error != null -> {
                Text(dlState.error, style = FcType.BodySmall, color = Fc.Negative)
                Spacer(Modifier.height(8.dp))
                DialogButton(
                    text = "Retry download",
                    onClick = onDownload,
                    filled = true,
                    tag = "speech_download_kokoro_button",
                )
            }
            else -> {
                DialogButton(
                    text = if (otherDlBusy) "Another download in progress…" else "Download (~${tier.approxMb} MB)",
                    onClick = onDownload,
                    filled = true,
                    enabled = !otherDlBusy,
                    tag = "speech_download_kokoro_button",
                )
            }
        }
    }
}
