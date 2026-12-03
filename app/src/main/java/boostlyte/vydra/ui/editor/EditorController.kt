package boostlyte.vydra.ui.editor

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import boostlyte.vydra.cloud.CaptionsGenerateResult
import boostlyte.vydra.cloud.SupabaseService
import boostlyte.vydra.cloud.UserProfile
import boostlyte.vydra.core.AdjustSettings
import boostlyte.vydra.core.AudioEqSettings
import boostlyte.vydra.core.BeatDetector
import boostlyte.vydra.core.BuiltInSfxCatalog
import boostlyte.vydra.core.AutoAssemblePreview
import boostlyte.vydra.core.AutoAssembleResult
import boostlyte.vydra.core.BlendModeKind
import boostlyte.vydra.core.CanvasBgSettings
import boostlyte.vydra.core.CaptionInfo
import boostlyte.vydra.core.CaptionLook
import boostlyte.vydra.core.CaptionStatus
import boostlyte.vydra.core.ChromaKeySettings
import boostlyte.vydra.core.ClipInfo
import boostlyte.vydra.core.ClipKind
import boostlyte.vydra.core.CropRect
import boostlyte.vydra.core.LaneKind
import boostlyte.vydra.core.MaskSettings
import boostlyte.vydra.core.MobileSession
import boostlyte.vydra.core.ModelPackage
import boostlyte.vydra.core.KokoroModelTier
import boostlyte.vydra.core.KokoroVoice
import boostlyte.vydra.core.OfflineKokoroTts
import boostlyte.vydra.core.Renderer
import boostlyte.vydra.core.DuckPreset
import boostlyte.vydra.core.RetentionPacing
import boostlyte.vydra.core.SessionStatus
import boostlyte.vydra.core.SilenceAnalysis
import boostlyte.vydra.core.SilencePreset
import boostlyte.vydra.core.SpeechAndCaptions
import boostlyte.vydra.core.SpeechRuntime
import boostlyte.vydra.core.SpeechSettings
import boostlyte.vydra.core.SpeedCurvePoint
import boostlyte.vydra.core.TextStyle
import boostlyte.vydra.core.TimelineEdits
import boostlyte.vydra.core.TimelineInfo
import boostlyte.vydra.core.TransitionInfo
import boostlyte.vydra.core.VideoProxyGenerator
import boostlyte.vydra.engine.Engine
import boostlyte.vydra.engine.ModelDownloads
import boostlyte.vydra.engine.ProjectEntry
import boostlyte.vydra.engine.Projects
import boostlyte.vydra.engine.runSuspendCatching
import boostlyte.vydra.engine.toBitmap
import boostlyte.vydra.engine.userMessage
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A tool's panel. */
sealed interface Panel {
    data object Speed : Panel
    data object SpeedCurve : Panel
    data object Volume : Panel
    data object Fade : Panel
    data object Opacity : Panel
    data object Filters : Panel
    data object Effects : Panel
    data object Adjust : Panel
    data object Crop : Panel
    data object Canvas : Panel
    data object Animation : Panel
    data object Keyframes : Panel
    data object Mask : Panel
    data object Blend : Panel
    data object ChromaKey : Panel
    data object Denoise : Panel
    /** The transition between [from] and [to] (either empty at the ends). */
    data class Transitions(val from: ULong?, val to: ULong?) : Panel
    /** Typing text: a new clip ([clip] empty), editing one, or a caption's words ([caption]). */
    data class TextInput(val clip: ULong?, val caption: ULong? = null) : Panel
    data object TextStyle : Panel
    data object AspectRatio : Panel
    data object Voiceover : Panel
    /** Captions: make them, and their look. */
    data object Captions : Panel
    /** Auto Assemble: match imported images to saved caption timestamps via Scene Map. */
    data object AutoAssemble : Panel
    /** Text to speech: new speech ([clip] empty) or saying a speech clip again. */
    data class Speech(val clip: ULong?) : Panel
    /** Stickers & shapes: new sticker ([clip] empty) or editing one. */
    data class StickerPicker(val clip: ULong?) : Panel
    data object Beats : Panel
    data object Sfx : Panel
    data object VoiceFx : Panel
    data object Silence : Panel
    data object Pacing : Panel
}

enum class SafeZoneMode(val label: String) {
    OFF("Off"),
    SHORTS("Shorts 9:16"),
    LONG_FORM("16:9 Safe"),
    THIRDS("3×3 Grid"),
}

/** The tool bar's submenus. */
enum class Submenu { None, Retime, ClipAudio, AddAudio, Files }

/** What the editor needs from the rest of the app. */
interface EditorHost {
    fun tell(message: String)
    /** Ask the user for media: [kind] picks the picker; [onPicked] gets what they chose. */
    fun pick(kind: PickKind, onPicked: (List<Uri>) -> Unit)
    fun close()
    fun export()
    /** Ask for the microphone; [onGranted] runs once it may be used. */
    fun requestMicrophone(onGranted: () -> Unit)
    val supabaseService: SupabaseService
    val accountProfile: UserProfile?
}

sealed interface TtsOutcome {
    data object Success : TtsOutcome
    data class Error(val message: String) : TtsOutcome
}

enum class PickKind { PhotosAndVideos, FilesVisual, FolderVisual, FilesAudio, ReplaceVisual, ExtractAudioVideo }

/**
 * The open project in the editor: the timeline as the engine last reported it, the playhead,
 * the picture at it, playback, the selection and the open tool. Every edit goes through [edit],
 * which runs it on the engine's command thread, re-reads the timeline and saves the project.
 */
@Stable
class EditorController(
    val engine: Engine,
    project: ProjectEntry,
    private val projects: Projects,
    private val scope: CoroutineScope,
    private val host: EditorHost,
) {
    private val session: MobileSession get() = engine.session

    var project by mutableStateOf(project)
        private set
    var timeline by mutableStateOf<TimelineInfo?>(null)
        private set
    var status by mutableStateOf<SessionStatus?>(null)
        private set
    var picture by mutableStateOf<ImageBitmap?>(null)
        private set
    var playhead by mutableLongStateOf(0L)
        private set
    var playing by mutableStateOf(false)
        private set
    var panel by mutableStateOf<Panel?>(null)
    var submenu by mutableStateOf(Submenu.None)
    /** Timeline zoom; 0 until the timeline knows its width. */
    var pxPerSecond by mutableFloatStateOf(0f)
    /** The player's height (px) when the user has resized it, else 0 (55 % of the room). */
    var playerHeight by mutableFloatStateOf(0f)
    /** The player's height (px) last laid out without a panel: kept while one is open. */
    var basePlayerPx = 0f
    /** The side-by-side layout's player width fraction. */
    var sideFraction by mutableFloatStateOf(0f)
    /** Busy with something the user waits for (importing media, optimizing preview). */
    var busy by mutableStateOf<String?>(null)
        private set
    /** Optional 0f..1f progress shown on the blocking loading overlay. */
    var busyProgress by mutableStateOf<Float?>(null)
        private set
    /** Whether the in-app device audio library sheet is open. */
    var showAudioLibrary by mutableStateOf(false)
    /** Background editing proxies are currently being prepared for smoother preview. */
    var optimizingPreview by mutableStateOf(false)
        private set
    /** Text being typed for a new text clip (shown on the preview until it is added). */
    var typing by mutableStateOf("")
    /** A clip is being dragged or trimmed: tools wait. */
    var gesture by mutableStateOf(false)
    /** Scene Map text preserved while user switches between Auto Assemble and Captions. */
    var sceneMapDraft by mutableStateOf("")
    /** Non-exported framing & safe-zone overlay guide shown over the preview monitor. */
    var safeZone by mutableStateOf(SafeZoneMode.OFF)
        private set
    /** Active contextual spotlight tutorial for the current toolbar toolkit, if showing. */
    var activeTutorial by mutableStateOf<ActiveToolkitTutorial?>(null)
        private set

    fun cycleSafeZone() {
        val w = timeline?.width?.toInt() ?: 1080
        val h = timeline?.height?.toInt() ?: 1920
        val portrait = h >= w
        safeZone = when (safeZone) {
            SafeZoneMode.OFF -> if (portrait) SafeZoneMode.SHORTS else SafeZoneMode.LONG_FORM
            SafeZoneMode.SHORTS -> SafeZoneMode.THIRDS
            SafeZoneMode.LONG_FORM -> SafeZoneMode.THIRDS
            SafeZoneMode.THIRDS -> SafeZoneMode.OFF
        }
    }

    fun maybeStartToolkitTutorial(kind: ToolkitKind, tools: List<Tool>) {
        if (activeTutorial != null || busy != null || panel != null || showAudioLibrary || gesture || playing) return
        if (tools.isEmpty()) return
        val ctx = projects.appContext
        if (ToolkitTutorialPrefs.isSeen(ctx, kind)) return
        val steps = ToolkitTutorialCatalog.buildSteps(tools)
        if (steps.isEmpty()) return
        ToolkitTutorialPrefs.markSeen(ctx, kind)
        activeTutorial = ActiveToolkitTutorial(kind = kind, steps = steps, index = 0)
    }

    fun replayToolkitTutorial(kind: ToolkitKind, tools: List<Tool>) {
        if (busy != null || tools.isEmpty()) return
        stop()
        panel = null
        showAudioLibrary = false
        val steps = ToolkitTutorialCatalog.buildSteps(tools)
        if (steps.isEmpty()) return
        ToolkitTutorialPrefs.markSeen(projects.appContext, kind)
        activeTutorial = ActiveToolkitTutorial(kind = kind, steps = steps, index = 0)
    }

    fun prevTutorialStep() {
        val cur = activeTutorial ?: return
        if (!cur.isFirst) {
            activeTutorial = cur.copy(index = cur.index - 1)
        }
    }

    fun nextTutorialStep() {
        val cur = activeTutorial ?: return
        if (cur.isLast) {
            activeTutorial = null
        } else {
            activeTutorial = cur.copy(index = cur.index + 1)
        }
    }

    fun dismissTutorial() {
        activeTutorial = null
    }

    val media = MediaCache(engine, scope)
    private var renderer: Renderer? = null
    private val player = Player()
    private var playJob: Job? = null
    private var saveJob: Job? = null
    private val saveMutex = kotlinx.coroutines.sync.Mutex()
    private var proxyJob: Job? = null
    private val proxyDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val proxyMutex = kotlinx.coroutines.sync.Mutex()
    private var lastSaved = -1L

    /** The preview's longest side in pixels (set by the preview from its size). */
    var previewSide = 720
        set(v) {
            field = v.coerceIn(160, 1280)
        }

    private data class FrameRequest(val time: Long, val draft: Boolean, val seq: Long)
    private val frameRequests = MutableStateFlow<FrameRequest?>(null)
    private var requestSeq = 0L
    private val bitmaps = arrayOfNulls<Bitmap>(3)
    private var nextBitmap = 0
    private var settleJob: Job? = null

    private data class PlacementRequest(
        val clip: ULong,
        val p: boostlyte.vydra.core.Placement,
        val merge: Boolean,
        val commit: Boolean,
        val seq: Long,
    )
    private val placementRequests = MutableStateFlow<PlacementRequest?>(null)
    private var placementSeq = 0L
    private var placementSettleJob: Job? = null
    var draggingPlacement by mutableStateOf(false)
        private set

    init {
        scope.launch { renderFrames() }
        scope.launch { collectPlacementRequests() }
    }

    // ---- reading ----

    val rateNum: Long get() = timeline?.rateNum ?: 30L
    val rateDen: Long get() = timeline?.rateDen ?: 1L
    val duration: Long get() = timeline?.duration ?: 0L
    val frameTicks: Long get() = TimelineMath.tickOfFrame(1, rateNum, rateDen)

    val selectedClip: ClipInfo?
        get() {
            val id = timeline?.selected ?: return null
            return timeline?.lanes?.firstNotNullOfOrNull { l -> l.clips.firstOrNull { it.id == id } }
        }

    /** The selected caption (picked here, not in the engine: captions aren't clips). */
    var selectedCaption by mutableStateOf<ULong?>(null)

    val selectedCaptionInfo: CaptionInfo?
        get() {
            val id = selectedCaption ?: return null
            return timeline?.captions?.firstOrNull { it.id == id }
        }

    val selectedTransition: TransitionInfo?
        get() {
            val id = timeline?.selectedTransition ?: return null
            return timeline?.transitions?.firstOrNull { it.id == id }
        }

    fun laneOf(clip: ULong): boostlyte.vydra.core.LaneInfo? = timeline?.lanes?.firstOrNull { l -> l.clips.any { it.id == clip } }

    fun isMain(clip: ULong): Boolean = laneOf(clip)?.kind == LaneKind.MAIN

    val mainClips: List<ClipInfo> get() = timeline?.lanes?.firstOrNull { it.kind == LaneKind.MAIN }?.clips.orEmpty()

    // ---- loading and saving ----

    /** Open the project: load or create its engine project, then show it. */
    suspend fun load(fresh: Boolean) {
        val t = engine.command {
            if (fresh || !project.projectFile.isFile) newProject(project.name, project.width.toUInt(), project.height.toUInt(), 30u)
            else openProject(project.projectFile.absolutePath)
        }
        timeline = t
        playhead = t.playhead
        refreshStatus()
        newRenderer()
        if (fresh) save()
        lastSaved = t.revision.toLong()
        if (!fresh) {
            scope.launch {
                val needed = prepareProxiesBlocking(updateBusy = true)
                if (needed) refresh()
            }
        } else {
            requestFrame(playhead, draft = false)
        }
    }

    private suspend fun refreshStatus() {
        status = engine.command { poll() }
    }

    private suspend fun newRenderer() {
        val r = runSuspendCatching { engine.command { renderer() } }.getOrNull() ?: return
        renderer = r
        media.renderer = r
    }

    /** Re-read the timeline after an edit; a new revision gets a new renderer and a save. */
    suspend fun refresh() {
        val t = runSuspendCatching { engine.command { timeline() } }.getOrNull() ?: return
        val changed = t.revision != timeline?.revision
        timeline = t
        // an edit that shortens the video past the playhead brings it back to the end
        playhead = if (t.playhead > t.duration) engine.command { setPlayhead(t.duration) } else t.playhead
        refreshStatus()
        if (changed) {
            newRenderer()
            scheduleSave()
        }
        requestFrame(playhead, draft = false)
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(400)
            save()
        }
    }

    /** Save the project file and its listing now. */
    suspend fun save() {
        val currentJob = currentCoroutineContext()[Job]
        val pending = saveJob
        if (pending != null && pending !== currentJob) {
            pending.cancel()
        }
        saveJob = null
        saveMutex.withLock {
            val t = timeline ?: return
            if (t.revision.toLong() == lastSaved) return
            val path = project.projectFile.absolutePath
            runSuspendCatching { engine.command { saveProject(path) } }
                .onFailure { host.tell(it.userMessage) }
                .onSuccess {
                    lastSaved = t.revision.toLong()
                    val p = project.copy(duration = t.duration, width = t.width.toInt(), height = t.height.toInt(), opened = System.currentTimeMillis())
                    project = p
                    withContext(Dispatchers.IO) { projects.write(p) }
                    val now = System.currentTimeMillis()
                    if (now - lastPoster > 20_000 || !p.poster.isFile) {
                        lastPoster = now
                        savePoster()
                    }
                }
        }
    }

    private var lastPoster = 0L

    /** The first frame, small, for the project's card on Home. */
    private suspend fun savePoster() {
        val r = renderer ?: return
        val bmp = withContext(engine.thumbnails) { runCatching { r.renderBitmap(0, 360u, false, null) }.getOrNull() } ?: return
        withContext(Dispatchers.IO) { projects.savePoster(project, bmp) }
    }

    /** Save and make the poster for Home (the first frame). */
    suspend fun close() {
        stop()
        cancelProxies()
        cancelCaptions()
        saveJob?.cancel()
        save()
        savePoster()
        media.release()
        // the natural voices' model and export buffers aren't needed on Home
        withContext(Dispatchers.IO) { runCatching { boostlyte.vydra.core.trimMemory() } }
    }

    fun scheduleProxies() {
        if (proxyJob?.isActive == true) return
        proxyJob = scope.launch {
            prepareProxiesBlocking(updateBusy = false)
        }
    }

    /**
     * Generates smooth-playback proxies for any unproxied videos on the timeline.
     * When [updateBusy] is true (e.g. right after import/replace), updates the blocking
     * loading overlay progress before allowing the user to edit or scrub.
     * Returns true if any proxy path was attached.
     */
    private suspend fun prepareProxiesBlocking(updateBusy: Boolean): Boolean {
        if (!proxyMutex.tryLock()) return false
        var updatedAny = false
        try {
            val profile = withContext(Dispatchers.IO) { VideoProxyGenerator.profileForDevice(projects.appContext) }
            val pending = runCatching { engine.command { videoItemsForProxy() } }.getOrDefault(emptyList())
            val proxyDir = project.proxyDir
            val needTranscode = ArrayList<Pair<ULong, String>>()

            for ((id, srcPath) in pending) {
                val outFile = File(proxyDir, "proxy_${id}.mp4")
                if (outFile.isFile && outFile.length() > 1024L) {
                    val changed = runCatching { engine.command { setProxyPath(id, outFile.absolutePath) } }.getOrDefault(false)
                    if (changed) updatedAny = true
                } else {
                    val should = withContext(Dispatchers.IO) { VideoProxyGenerator.shouldCreateProxy(srcPath, profile) }
                    if (should) needTranscode += id to srcPath
                }
            }

            if (needTranscode.isEmpty()) {
                if (updatedAny) requestFrame(playhead, draft = false)
                return updatedAny
            }

            if (!updateBusy) optimizingPreview = true
            val total = needTranscode.size
            for ((idx, item) in needTranscode.withIndex()) {
                if (!scope.isActive) break
                val (itemId, srcPath) = item
                val outFile = File(proxyDir, "proxy_${itemId}.mp4")
                if (updateBusy) {
                    busyProgress = idx.toFloat() / total.toFloat()
                    busy = if (total == 1) {
                        "Adjusting video for smooth preview (0%)…"
                    } else {
                        "Adjusting video ${idx + 1}/$total for smooth preview…"
                    }
                }
                val ready = withContext(proxyDispatcher) {
                    VideoProxyGenerator.generateProxy(
                        srcPath = srcPath,
                        outFile = outFile,
                        profile = profile,
                        onProgress = { itemProgress ->
                            if (updateBusy) {
                                val overall = (idx + itemProgress) / total.toFloat()
                                val pct = (itemProgress * 100f).toInt().coerceIn(0, 100)
                                scope.launch(androidx.compose.ui.platform.AndroidUiDispatcher.Main) {
                                    if (busy != null) {
                                        busyProgress = overall
                                        busy = if (total == 1) {
                                            "Adjusting video for smooth preview ($pct%)…"
                                        } else {
                                            "Adjusting video ${idx + 1}/$total ($pct%)…"
                                        }
                                    }
                                }
                            }
                        },
                        isCancelled = { !scope.isActive },
                    )
                }
                if (!scope.isActive) break
                if (ready && outFile.isFile) {
                    val changed = runCatching { engine.command { setProxyPath(itemId, outFile.absolutePath) } }.getOrDefault(false)
                    if (changed) updatedAny = true
                }
            }
            if (updatedAny && !updateBusy) {
                refresh()
            }
            return updatedAny
        } finally {
            optimizingPreview = false
            if (updateBusy) busyProgress = null
            if (updatedAny) save()
            proxyMutex.unlock()
        }
    }

    fun cancelProxies() {
        proxyJob?.cancel()
        proxyJob = null
        optimizingPreview = false
    }

    // ---- editing ----

    /**
     * Run an edit on the engine's command thread; then show the result. Playback stops first.
     * Errors become a message.
     */
    fun edit(block: MobileSession.() -> Unit) {
        stop()
        scope.launch {
            try {
                engine.command { block() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
            refresh()
        }
    }

    /** An edit that runs in the background without stopping playback or saving (slider drags). */
    fun quickEdit(block: MobileSession.() -> Unit) {
        scope.launch {
            try {
                engine.command { block() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
            refresh()
        }
    }

    fun undo() = edit { undo() }
    fun redo() = edit { redo() }

    fun select(clip: ULong?) {
        submenu = Submenu.None
        if (panel !is Panel.TextInput) panel = null
        selectedCaption = null
        quickEdit { select(clip) }
    }

    fun selectCaption(id: ULong) {
        submenu = Submenu.None
        if (panel !is Panel.TextInput && panel != Panel.Captions) panel = null
        selectedCaption = id
        if (timeline?.selected != null || timeline?.selectedTransition != null) quickEdit { select(null) }
    }

    fun selectTransition(t: TransitionInfo) {
        submenu = Submenu.None
        quickEdit { selectTransition(t.id) }
    }

    // ---- playhead and playback ----

    /** Move the playhead (the timeline scrolls under it); [draft] while the finger moves. */
    fun seek(t: Long, draft: Boolean = true) {
        if (playing) stop()
        val c = t.coerceIn(0L, duration.coerceAtLeast(0L))
        playhead = c
        requestFrame(c, draft)
        scope.launch { engine.command { setPlayhead(c) } }
    }

    /** The finger left the timeline: draw the frame at full quality. */
    fun settle() {
        requestFrame(playhead, draft = false)
    }

    fun step(frames: Int) {
        val f = TimelineMath.frames(playhead, rateNum, rateDen) + frames
        seek(TimelineMath.tickOfFrame(f.coerceAtLeast(0), rateNum, rateDen), draft = false)
    }

    fun togglePlay() = if (playing) stop() else play()

    fun play() {
        val end = duration
        if (end <= 0) return
        if (playhead >= end - frameTicks) playhead = 0
        playRange(playhead, end, back = null)
    }

    /** Play from [from] to [to], then stop there, or go back to [back] if given. */
    private fun playRange(from: Long, to: Long, back: Long?) {
        val currentRenderer = renderer
        if (currentRenderer == null) {
            scope.launch {
                newRenderer()
                renderer?.let { startPlayback(it, from, to, back) }
            }
            return
        }
        startPlayback(currentRenderer, from, to, back)
    }

    private fun startPlayback(r: Renderer, from: Long, to: Long, back: Long?) {
        if (playing) {
            playing = false
            playJob?.cancel()
            playJob = null
            player.stop()
        }
        val end = to.coerceIn(0L, duration)
        var start = from.coerceIn(0L, end)
        if (end - start < frameTicks) {
            if (back == null && end > 0L) start = 0L else return
        }
        playhead = start
        playing = true
        player.start(r, start, end)
        // the UI thread's dispatcher brings the display's frame clock (the view model's scope has none)
        playJob = scope.launch(androidx.compose.ui.platform.AndroidUiDispatcher.Main) {
            while (isActive && playing) {
                withFrameNanos { }
                val t = player.position().coerceAtMost(end)
                playhead = t
                requestFrame(t, draft = true)
                if (t >= end) break
            }
            if (playing) {
                playing = false
                player.stop()
                if (back != null) playhead = back.coerceIn(0L, duration)
                engine.command { setPlayhead(playhead) }
                requestFrame(playhead, draft = false)
            }
        }
    }

    /** Play the transition between [from] and [to], start to end; the playhead stays at its end. */
    private fun previewTransition(from: ULong?, to: ULong?) {
        val tr = timeline?.transitions?.firstOrNull { it.from == from && it.to == to } ?: return
        playRange(tr.start, tr.start + tr.duration, back = null)
    }

    fun stop() {
        if (!playing) return
        playing = false
        playJob?.cancel()
        playJob = null
        player.stop()
        val t = playhead
        scope.launch {
            engine.command { setPlayhead(t) }
            requestFrame(t, draft = false)
        }
    }

    private fun requestFrame(t: Long, draft: Boolean) {
        settleJob?.cancel()
        frameRequests.value = FrameRequest(t, draft, ++requestSeq)
    }

    private suspend fun renderFrames() {
        frameRequests.filterNotNull().collect { req ->
            val r = renderer ?: return@collect
            val side = if (req.draft && (playing || draggingPlacement)) (previewSide * 3 / 4).coerceAtLeast(160) else previewSide
            val targetReuse = bitmaps[nextBitmap]
            val bmp = withContext(engine.preview) {
                runCatching { r.renderBitmap(req.time, side.toUInt(), req.draft, null, targetReuse) }.getOrNull()
            } ?: return@collect
            bitmaps[nextBitmap] = bmp
            nextBitmap = (nextBitmap + 1) % bitmaps.size
            picture = bmp.asImageBitmap()
            // a draft that is still the newest wish is redrawn properly once things settle
            if (req.draft && !playing && frameRequests.value?.seq == req.seq) {
                settleJob?.cancel()
                settleJob = scope.launch {
                    delay(120)
                    if (frameRequests.value?.seq == req.seq && !playing) {
                        requestFrame(req.time, draft = false)
                    }
                }
            }
        }
    }

    // ---- adding media ----

    /** Open the custom in-app audio library browser (displays only device audio files). */
    fun openAudioLibrary() {
        submenu = Submenu.None
        showAudioLibrary = true
    }

    /** Add pictures and videos from the phone's gallery, files, or sounds from files. */
    fun addMedia(kind: PickKind) {
        submenu = Submenu.None
        host.pick(kind) { uris -> if (uris.isNotEmpty()) importAndAdd(uris, audio = kind == PickKind.FilesAudio) }
    }

    /** Add picture-in-picture overlay media on an overlay lane at the playhead. */
    fun addOverlay(kind: PickKind) {
        submenu = Submenu.None
        host.pick(kind) { uris -> if (uris.isNotEmpty()) importAndAdd(uris, audio = false, overlay = true) }
    }

    /** Add picked media; [first] is a new project's starting media, which can't be undone away. */
    fun importAndAdd(uris: List<Uri>, audio: Boolean, first: Boolean = false, overlay: Boolean = false) {
        stop()
        proxyJob?.cancel()
        scope.launch {
            busy = if (audio) "Importing audio…" else if (overlay) "Adding overlay…" else "Adding media…"
            busyProgress = null
            try {
                val paths = withContext(Dispatchers.IO) { uris.mapNotNull { u -> runCatching { projects.importUri(project, u).absolutePath }.getOrNull() } }
                if (paths.isEmpty()) {
                    host.tell("That file can't be added.")
                } else {
                    engine.command {
                        when {
                            audio -> addAudio(paths)
                            overlay -> addOverlay(paths)
                            else -> addMedia(paths)
                        }
                        if (first) forgetHistory()
                    }
                    if (paths.size < uris.size) host.tell("Some files couldn't be added.")
                    if (!audio) {
                        prepareProxiesBlocking(updateBusy = true)
                    }
                    busy = if (audio) "Preparing audio…" else "Preparing timeline…"
                    busyProgress = null
                    withContext(Dispatchers.IO) { boostlyte.vydra.core.RenderCaches.prewarmAudio(paths, 48_000) }
                }
                refresh()
                save()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            } finally {
                busy = null
                busyProgress = null
            }
        }
    }

    fun replaceSelected() {
        val c = selectedClip ?: return
        host.pick(PickKind.ReplaceVisual) { uris ->
            val u = uris.firstOrNull() ?: return@pick
            stop()
            proxyJob?.cancel()
            scope.launch {
                busy = "Replacing media…"
                busyProgress = null
                try {
                    val path = withContext(Dispatchers.IO) { projects.importUri(project, u).absolutePath }
                    engine.command { replace(c.id, path) }
                    prepareProxiesBlocking(updateBusy = true)
                    busy = "Preparing preview…"
                    busyProgress = null
                    withContext(Dispatchers.IO) { boostlyte.vydra.core.RenderCaches.prewarmAudio(listOf(path), 48_000) }
                    refresh()
                    save()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    host.tell(e.userMessage)
                } finally {
                    busy = null
                    busyProgress = null
                }
            }
        }
    }

    /** Extract the sound of a video the user picks, onto an audio lane at the playhead. */
    fun extractAudioFromFile() {
        submenu = Submenu.None
        host.pick(PickKind.ExtractAudioVideo) { uris -> if (uris.isNotEmpty()) importAndAdd(uris, audio = true) }
    }

    // ---- clip tools ----

    private inline fun withSelected(block: (ClipInfo) -> Unit) {
        selectedClip?.let(block)
    }

    fun split() = withSelected { c -> edit { split(c.id) } }
    fun delete() = withSelected { c -> panel = null; submenu = Submenu.None; edit { deleteClip(c.id) } }
    fun duplicate() = withSelected { c -> edit { duplicate(c.id) } }
    fun freeze() = withSelected { c -> submenu = Submenu.None; edit { freeze(c.id) } }
    fun extractAudio() = withSelected { c -> submenu = Submenu.None; edit { extractAudio(c.id) } }
    fun toggleMirror() = withSelected { c -> edit { setFlip(c.id, true, !c.mirrored) } }
    fun toggleFlip() = withSelected { c -> edit { setFlip(c.id, false, !c.flipped) } }
    fun addBlank() = edit { addBlank() }

    fun switchTrack() = withSelected { c -> submenu = Submenu.None; edit { switchTrack(c.id) } }

    fun setSpeed(speed: Double, done: Boolean) = withSelected { c ->
        if (done) edit { setSpeed(c.id, speed) }
    }

    fun setSpeedCurve(points: List<SpeedCurvePoint>, done: Boolean = true) = withSelected { c ->
        if (done) edit { setSpeedCurve(c.id, points) } else quickEdit { setSpeedCurve(c.id, points) }
    }

    fun setVolume(v: Double) = withSelected { c -> quickEdit { setVolume(c.id, v, true) } }
    fun toggleVolumeKeyframe() = withSelected { c -> edit { toggleVolumeKeyframe(c.id, playhead) } }
    fun clearVolumeKeyframes() = withSelected { c -> edit { clearVolumeKeyframes(c.id) } }
    fun jumpVolumeKeyframe(next: Boolean) {
        val c = selectedClip ?: return
        if (c.volumeKeyframes.isEmpty()) return
        val rel = (playhead - c.start).coerceIn(0L, c.duration)
        val tol = (frameTicks * 2).coerceAtLeast(1L)
        val target = if (next) {
            c.volumeKeyframes.firstOrNull { it.timeOffsetTicks > rel + tol }
                ?: c.volumeKeyframes.first()
        } else {
            c.volumeKeyframes.lastOrNull { it.timeOffsetTicks < rel - tol }
                ?: c.volumeKeyframes.last()
        }
        seek(c.start + target.timeOffsetTicks, draft = false)
    }
    fun setMuted(m: Boolean) = withSelected { c -> edit { setMuted(c.id, m) } }
    fun setFades(fadeIn: Long, fadeOut: Long) = withSelected { c -> edit { setFades(c.id, fadeIn, fadeOut) } }
    fun setDenoise(amount: Double, merge: Boolean, all: Boolean = false) = withSelected { c -> quickEdit { setDenoise(c.id, amount, merge, all) } }
    fun setOpacity(v: Double, all: Boolean = false) = withSelected { c -> quickEdit { setOpacity(c.id, v, !all, all) } }
    fun toggleVisualKeyframe() = withSelected { c -> edit { toggleVisualKeyframe(c.id, playhead) } }
    fun clearVisualKeyframes() = withSelected { c -> edit { clearVisualKeyframes(c.id) } }
    fun jumpVisualKeyframe(next: Boolean) {
        val c = selectedClip ?: return
        if (c.visualKeyframes.isEmpty()) return
        val rel = (playhead - c.start).coerceIn(0L, c.duration)
        val tol = (frameTicks * 2).coerceAtLeast(1L)
        val target = if (next) {
            c.visualKeyframes.firstOrNull { it.timeOffsetTicks > rel + tol }
                ?: c.visualKeyframes.first()
        } else {
            c.visualKeyframes.lastOrNull { it.timeOffsetTicks < rel - tol }
                ?: c.visualKeyframes.last()
        }
        seek(c.start + target.timeOffsetTicks, draft = false)
    }

    data class KeyframeButtonState(
        val enabled: Boolean,
        val active: Boolean,
        val isVolume: Boolean,
    )

    fun keyframeButtonState(): KeyframeButtonState {
        val c = selectedClip ?: return KeyframeButtonState(enabled = false, active = false, isVolume = false)
        val insideClip = playhead >= c.start && playhead <= c.start + c.duration
        val rel = (playhead - c.start).coerceIn(0L, c.duration)
        val tol = maxOf(frameTicks * 2L, (boostlyte.vydra.core.TPS * 0.08).toLong())
        val isAudioMode = c.kind == ClipKind.AUDIO ||
            (c.kind == ClipKind.VIDEO && c.hasAudio && (panel == Panel.Volume || submenu == Submenu.ClipAudio))
        return when {
            isAudioMode -> KeyframeButtonState(
                enabled = insideClip && !c.muted,
                active = c.volumeKeyframes.any { kotlin.math.abs(it.timeOffsetTicks - rel) <= tol },
                isVolume = true,
            )
            c.kind == ClipKind.VIDEO || c.kind == ClipKind.IMAGE || c.kind == ClipKind.TEXT || c.kind == ClipKind.STICKER -> KeyframeButtonState(
                enabled = insideClip,
                active = c.visualKeyframes.any { kotlin.math.abs(it.timeOffsetTicks - rel) <= tol },
                isVolume = false,
            )
            else -> KeyframeButtonState(enabled = false, active = false, isVolume = false)
        }
    }

    fun toggleKeyframeAtPlayhead() {
        val st = keyframeButtonState()
        if (!st.enabled) return
        if (st.isVolume) toggleVolumeKeyframe() else toggleVisualKeyframe()
    }
    fun setMask(mask: MaskSettings, merge: Boolean, all: Boolean = false) = withSelected { c -> quickEdit { setMask(c.id, mask, merge, all) } }
    fun setBlendMode(mode: BlendModeKind, all: Boolean = false) = withSelected { c -> edit { setBlendMode(c.id, mode, all) } }
    fun setChromaKey(ck: ChromaKeySettings, merge: Boolean, all: Boolean = false) = withSelected { c -> quickEdit { setChromaKey(c.id, ck, merge, all) } }
    suspend fun rawPreviewFrame(clipId: ULong, time: Long, maxSide: UInt = 320u): ImageBitmap? {
        val r = renderer ?: return null
        return withContext(engine.thumbnails) {
            runCatching { r.rawClipPreview(clipId, time, maxSide).toBitmap()?.asImageBitmap() }.getOrNull()
        }
    }
    suspend fun sampleClipColor(clipId: ULong, time: Long, normX: Double, normY: Double): UInt? {
        val r = renderer ?: return null
        return withContext(engine.thumbnails) {
            runCatching { r.sampleClipColor(clipId, time, normX, normY) }.getOrNull()
        }
    }
    fun setFilter(id: String, amount: Double, merge: Boolean, all: Boolean = false) = withSelected { c -> quickEdit { setFilter(c.id, id, amount, merge, all) } }
    fun setEffect(id: String, amount: Double, merge: Boolean, all: Boolean = false) = withSelected { c -> quickEdit { setEffect(c.id, id, amount, merge, all) } }
    fun setAdjust(adjust: AdjustSettings, merge: Boolean, all: Boolean = false) = withSelected { c -> quickEdit { setAdjust(c.id, adjust, merge, all) } }
    fun setCrop(crop: CropRect, merge: Boolean) = withSelected { c -> quickEdit { setCrop(c.id, crop, merge) } }
    fun setCanvasBg(bg: CanvasBgSettings, merge: Boolean) = quickEdit { setCanvasBg(bg, merge) }
    fun setClipAnimation(isIn: Boolean, animId: String, durationTicks: Long, merge: Boolean, all: Boolean = false) =
        withSelected { c -> quickEdit { setClipAnimation(c.id, isIn, animId, durationTicks, merge, all) } }

    fun addSticker(stickerId: String, color: UInt? = null) {
        stop()
        scope.launch {
            try {
                val cid = engine.command { addSticker(stickerId, color) }
                refresh()
                panel = Panel.StickerPicker(cid)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
        }
    }

    fun setSticker(clip: ULong, stickerId: String, color: UInt) = quickEdit { setSticker(clip, stickerId, color) }

    fun addAdjustmentClip() {
        stop()
        scope.launch {
            try {
                engine.command { addAdjustmentClip() }
                refresh()
                panel = Panel.Adjust
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
        }
    }

    fun toggleBeatMarker() = withSelected { c -> edit { toggleBeatMarker(c.id, playhead) } }
    fun clearBeatMarkers() = withSelected { c -> edit { clearBeatMarkers(c.id) } }
    fun jumpBeatMarker(next: Boolean) {
        val c = selectedClip ?: return
        if (c.beatMarkers.isEmpty()) return
        val rel = (playhead - c.start).coerceIn(0L, c.duration)
        val tol = (frameTicks * 2).coerceAtLeast(1L)
        val target = if (next) {
            c.beatMarkers.firstOrNull { it > rel + tol } ?: c.beatMarkers.first()
        } else {
            c.beatMarkers.lastOrNull { it < rel - tol } ?: c.beatMarkers.last()
        }
        seek(c.start + target, draft = false)
    }

    var detectingBeats by mutableStateOf(false)
        private set

    fun autoDetectBeats() {
        val c = selectedClip ?: return
        if (detectingBeats || c.path.isBlank()) return
        stop()
        detectingBeats = true
        scope.launch {
            try {
                val markers = withContext(Dispatchers.IO) {
                    BeatDetector.detectBeatOffsets(
                        path = c.path,
                        sampleRate = 48_000,
                        clipDurationTicks = c.duration,
                        sourceInTicks = c.sourceIn,
                        uniformSpeed = c.speed,
                        speedCurve = c.speedCurve,
                    )
                }
                if (markers.isEmpty()) {
                    host.tell("No clear beats detected in this audio.")
                } else {
                    engine.command { setBeatMarkers(c.id, markers) }
                    refresh()
                    host.tell("Added ${markers.size} beat markers.")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            } finally {
                detectingBeats = false
            }
        }
    }

    fun setAudioEffect(effect: AudioEqSettings, merge: Boolean, all: Boolean = false) =
        withSelected { c -> quickEdit { setAudioEffect(c.id, effect, merge, all) } }

    fun autoDuckSelected(preset: DuckPreset) {
        val c = selectedClip ?: return
        stop()
        scope.launch {
            try {
                val res = engine.command { autoDuckClip(c.id, preset.ratio) }
                refresh()
                save()
                val segLabel = if (res.duckedSegments == 1) "1 voice cue" else "${res.duckedSegments} voice cues"
                host.tell("Auto-ducked under $segLabel.")
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
        }
    }

    suspend fun analyzeClipSilence(clipId: ULong, preset: SilencePreset): Result<SilenceAnalysis> =
        runSuspendCatching { engine.command { analyzeSilence(clipId, preset) } }

    fun removeClipSilence(preset: SilencePreset) {
        val c = selectedClip ?: return
        stop()
        scope.launch {
            try {
                val res = engine.command { applySilenceRemoval(c.id, preset) }
                refresh()
                save()
                val sec = "%.1fs".format(res.savedTicks.toDouble() / boostlyte.vydra.core.TPS.toDouble())
                host.tell("Removed ${res.pausesRemoved} pause${if (res.pausesRemoved == 1) "" else "s"} • Saved $sec.")
                panel = null
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
        }
    }

    fun applyBatchKenBurns(clear: Boolean = false) {
        stop()
        scope.launch {
            try {
                val n = engine.command { applyBatchKenBurnsMain(clear) }
                refresh()
                save()
                host.tell(
                    if (clear) "Cleared motion on $n clip${if (n == 1) "" else "s"}."
                    else "Applied varied Ken Burns motion to $n clip${if (n == 1) "" else "s"}.",
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
        }
    }

    fun applyBatchTransitions(clear: Boolean = false) {
        stop()
        scope.launch {
            try {
                val res = engine.command { applyBatchTransitionsMain(clear) }
                refresh()
                save()
                host.tell(
                    if (clear) "Cleared main track transitions."
                    else "Added ${res.transitionsCount} seamless transition${if (res.transitionsCount == 1) "" else "s"}.",
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
        }
    }

    fun applyRetentionPunchZoom(
        intervalSec: Double,
        zoomScale: Double,
        syncToBeats: Boolean,
        clear: Boolean = false,
    ) {
        val targetId = selectedClip?.id
        stop()
        scope.launch {
            try {
                val count = engine.command {
                    applyRetentionPunchZoom(targetId, intervalSec, zoomScale, syncToBeats, clear)
                }
                refresh()
                save()
                host.tell(
                    if (clear) "Cleared punch-in zoom keyframes."
                    else "Added $count retention zoom keyframes.",
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
        }
    }

    fun addBuiltInSfx(sfxId: String) {
        stop()
        scope.launch {
            try {
                val sfxDir = File(project.mediaDir, "sfx")
                val wavFile = withContext(Dispatchers.IO) {
                    BuiltInSfxCatalog.ensureSfxWav(sfxId, sfxDir)
                }
                val def = BuiltInSfxCatalog.find(sfxId)
                engine.command {
                    val ids = addAudio(listOf(wavFile.absolutePath))
                    ids.lastOrNull()?.let { select(it) }
                }
                withContext(Dispatchers.IO) {
                    boostlyte.vydra.core.RenderCaches.prewarmAudio(listOf(wavFile.absolutePath), 48_000)
                }
                refresh()
                save()
                if (def != null) host.tell("Added ${def.name}")
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
        }
    }

    /** Put a transition on a cut (none for a blank [preset]) and play it. */
    fun setTransition(from: ULong?, to: ULong?, preset: String, seconds: Double, all: Boolean = false) {
        stop()
        scope.launch {
            try {
                engine.command { setTransition(from, to, preset, seconds, all) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
            refresh()
            if (preset.isNotEmpty()) previewTransition(from, to)
        }
    }

    fun setTransitionDuration(id: ULong, seconds: Double) {
        stop()
        scope.launch {
            try {
                engine.command { setTransitionDuration(id, seconds) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
            refresh()
            val tr = timeline?.transitions?.firstOrNull { it.id == id } ?: return@launch
            previewTransition(tr.from, tr.to)
        }
    }

    suspend fun maxTransition(from: ULong?, to: ULong?): Double = runSuspendCatching { engine.command { maxTransition(from, to) } }.getOrDefault(5.0)

    fun trim(clip: ULong, head: Boolean, delta: Long) = edit { trim(clip, head, delta) }
    fun reorder(clip: ULong, index: Int) = edit { reorder(clip, index.toUInt()) }
    fun move(clip: ULong, lane: Int, start: Long) = edit { moveClip(clip, lane, start) }

    fun setAspect(num: Int, den: Int) = edit { setAspect(num.toUInt(), den.toUInt()) }

    // ---- text ----

    fun addText(text: String) = edit { addText(text) }
    fun setText(clip: ULong, text: String) = edit { setText(clip, text) }

    suspend fun textStyle(clip: ULong): TextStyle? = runCatching { engine.command { textStyle(clip) } }.getOrNull()

    fun setTextStyle(clip: ULong, style: TextStyle, merge: Boolean, all: Boolean = false) = quickEdit { setTextStyle(clip, style, merge, all) }

    // ---- offline Kokoro speech ----

    val isSignedIn: Boolean get() = host.accountProfile != null

    fun showMessage(message: String) = host.tell(message)

    fun offlineVoices(tier: KokoroModelTier = KokoroModelTier.FAST): List<KokoroVoice> =
        OfflineKokoroTts.voicesFor(tier)

    fun kokoroPackage(tier: KokoroModelTier = KokoroModelTier.FAST): ModelPackage =
        OfflineKokoroTts.modelPackage(tier)

    fun isKokoroInstalled(tier: KokoroModelTier = KokoroModelTier.FAST): Boolean =
        OfflineKokoroTts.isInstalled(tier)

    fun startKokoroDownload(tier: KokoroModelTier = KokoroModelTier.FAST, onDone: () -> Unit = {}) {
        ModelDownloads.dismiss()
        ModelDownloads.start(kokoroPackage(tier), onDone)
    }

    fun cancelKokoroDownload() {
        ModelDownloads.cancel()
    }

    private fun kokoroPreviewCacheDir(): File {
        val base = SpeechRuntime.appContext?.cacheDir ?: project.dir
        return File(base, "kokoro-previews")
    }

    fun hasCachedVoiceSample(voice: KokoroVoice, tier: KokoroModelTier = KokoroModelTier.FAST): Boolean =
        OfflineKokoroTts.isVoiceSampleCached(kokoroPreviewCacheDir(), voice.id, tier)

    suspend fun generateVoiceSample(
        voice: KokoroVoice,
        tier: KokoroModelTier = KokoroModelTier.FAST,
        cancel: boostlyte.vydra.core.CancelToken? = null,
    ): Result<File> = withContext(Dispatchers.IO) {
        runSuspendCatching {
            OfflineKokoroTts.generateVoiceSampleWav(
                voiceId = voice.id,
                cacheDir = kokoroPreviewCacheDir(),
                tier = tier,
                cancel = cancel,
            )
        }
    }

    suspend fun generateOfflineVoicePreview(
        voice: KokoroVoice,
        sampleText: String,
        pace: Double,
        pitch: Int,
        tier: KokoroModelTier = KokoroModelTier.FAST,
        cancel: boostlyte.vydra.core.CancelToken? = null,
        onChunkProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Result<File> = withContext(Dispatchers.IO) {
        runSuspendCatching {
            OfflineKokoroTts.generatePreviewWav(
                voiceId = voice.id,
                sampleText = sampleText,
                pace = pace,
                pitchStep = pitch,
                cacheDir = kokoroPreviewCacheDir(),
                tier = tier,
                cancel = cancel,
                onChunkProgress = onChunkProgress,
            )
        }
    }

    suspend fun speechSettings(clip: ULong): SpeechSettings? =
        runSuspendCatching { engine.command { speechSettings(clip) } }.getOrNull()

    /**
     * Generate 100% offline chunked Kokoro neural TTS WAV (or reuse an already-previewed WAV matching
     * the exact script & voice settings) and add or replace the speech clip on the timeline.
     */
    suspend fun generateAndAddSpeech(
        clip: ULong?,
        st: SpeechSettings,
        tier: KokoroModelTier = KokoroModelTier.FAST,
        cachedPreviewWav: File? = null,
        onChunkProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): TtsOutcome {
        stop()
        val dir = project.mediaDir.apply { mkdirs() }
        val outFile = File(dir, "kokoro_tts_${System.currentTimeMillis()}.wav")
        return try {
            withContext(Dispatchers.IO) {
                if (cachedPreviewWav != null && cachedPreviewWav.isFile && cachedPreviewWav.length() > 44L) {
                    cachedPreviewWav.copyTo(outFile, overwrite = true)
                    onChunkProgress(1, 1)
                } else {
                    OfflineKokoroTts.synthesizeToWav(
                        text = st.text,
                        voiceId = st.voice,
                        pace = st.pace,
                        pitchStep = st.pitch,
                        outWavFile = outFile,
                        tier = tier,
                        onChunkProgress = onChunkProgress,
                    )
                }
            }
            engine.command {
                if (clip == null) addSpeechFile(outFile.absolutePath, st)
                else editSpeechFile(clip, outFile.absolutePath, st)
            }
            refresh()
            TtsOutcome.Success
        } catch (ce: CancellationException) {
            runCatching { outFile.delete() }
            throw ce
        } catch (e: Exception) {
            runCatching { outFile.delete() }
            val msg = e.userMessage
            host.tell(msg)
            TtsOutcome.Error(msg)
        }
    }

    // ---- captions & auto assemble ----

    /** Captions being made: how far along (null when nothing is running). */
    var captionProgress by mutableStateOf<CaptionStatus?>(null)
        private set
    var captionError by mutableStateOf<String?>(null)
        private set
    private var captionOnlineJob: Job? = null
    @Volatile
    private var captionCancelled = false

    fun clearCaptionError() {
        captionError = null
    }

    val hasGeneratedCaptions: Boolean
        get() {
            val t = timeline ?: return false
            return t.captions.isNotEmpty() && t.hasTranscriptTimestamps
        }

    /**
     * Generates online captions with word-level timestamps.
     */
    fun makeCaptions(language: String) {
        if (captionProgress != null) return
        stop()
        captionCancelled = false
        captionError = null
        captionProgress = CaptionStatus(0.08, "Generating", false, null, 0u)
        captionOnlineJob = scope.launch {
            val baseCache = SpeechRuntime.appContext?.cacheDir ?: project.dir
            val tmpWav = File(baseCache, "captions_upload_${project.id}_${System.currentTimeMillis()}.wav")
            var shouldDeleteTmp = false
            try {
                suspend fun runAttempt(prepared: SpeechAndCaptions.PreparedCaptionAudio): CaptionsGenerateResult =
                    host.supabaseService.transcribeCaptions(
                        audioPathOrUri = prepared.uploadPathOrUri,
                        audioDurationSeconds = prepared.durationSeconds,
                        projectId = project.id,
                        audioAssetId = prepared.audioAssetId,
                        language = language,
                        mimeHint = prepared.mimeHint,
                        isCancelled = { captionCancelled },
                        onStage = { frac, _ ->
                            scope.launch(androidx.compose.ui.platform.AndroidUiDispatcher.Main) {
                                if (captionProgress != null && !captionCancelled) {
                                    captionProgress = CaptionStatus(frac.coerceIn(0.05, 0.95), "Generating", false, null, 0u)
                                }
                            }
                        },
                    )

                val initialPrepared = engine.command {
                    prepareTimelineAudioForCaptions(project.id, tmpWav.absolutePath, forceWav = false)
                }
                shouldDeleteTmp = initialPrepared.shouldDeleteUploadFile
                if (captionCancelled || !isActive) return@launch

                var res = runAttempt(initialPrepared)
                if (!captionCancelled && isActive &&
                    res is CaptionsGenerateResult.Error &&
                    res.canFallbackToWav &&
                    !initialPrepared.shouldDeleteUploadFile
                ) {
                    captionProgress = CaptionStatus(0.20, "Generating", false, null, 0u)
                    val wavPrepared = engine.command {
                        prepareTimelineAudioForCaptions(project.id, tmpWav.absolutePath, forceWav = true)
                    }
                    shouldDeleteTmp = wavPrepared.shouldDeleteUploadFile
                    if (captionCancelled || !isActive) return@launch
                    res = runAttempt(wavPrepared)
                }

                when (res) {
                    is CaptionsGenerateResult.Success -> {
                        if (captionCancelled || !isActive) return@launch
                        captionProgress = CaptionStatus(0.95, "Generating", false, null, 0u)
                        val count = engine.command { applyOnlineCaptions(res.transcript) }
                        if (count == 0) {
                            captionError = "No spoken words with timestamps were returned."
                            host.tell("No spoken words with timestamps were returned.")
                        }
                    }
                    is CaptionsGenerateResult.InsufficientCredits -> {
                        if (!captionCancelled) {
                            captionError = res.message
                            host.tell(res.message)
                        }
                    }
                    is CaptionsGenerateResult.AuthRequired -> {
                        if (!captionCancelled) {
                            captionError = res.message
                            host.tell(res.message)
                        }
                    }
                    is CaptionsGenerateResult.Error -> {
                        if (!captionCancelled && res.message != "cancelled") {
                            captionError = res.message
                            host.tell(res.message)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!captionCancelled) {
                    captionError = e.userMessage
                    host.tell(e.userMessage)
                }
            } finally {
                if (shouldDeleteTmp) {
                    withContext(Dispatchers.IO) { runCatching { tmpWav.delete() } }
                }
                captionOnlineJob = null
                captionProgress = null
            }
            refresh()
            save()
        }
    }

    fun cancelCaptions() {
        captionCancelled = true
        captionOnlineJob?.cancel()
        captionOnlineJob = null
        captionProgress = null
    }

    suspend fun previewAutoAssemble(sceneMap: String): AutoAssemblePreview? =
        runSuspendCatching { engine.command { previewAutoAssemble(sceneMap) } }.getOrNull()

    suspend fun runAutoAssemble(
        sceneMap: String,
        applyKenBurns: Boolean,
        applyTransitions: Boolean,
    ): AutoAssembleResult? {
        stop()
        return try {
            val result = engine.command {
                applyAutoAssemble(sceneMap, applyKenBurns, applyTransitions)
            }
            refresh()
            save()
            result
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            host.tell(e.userMessage)
            null
        }
    }

    suspend fun captionLook(): CaptionLook? = runSuspendCatching { engine.command { captionLook() } }.getOrNull()

    fun setCaptionLook(look: CaptionLook, merge: Boolean) = quickEdit { setCaptionLook(look, merge) }

    fun setCaptionText(id: ULong, text: String) = edit { setCaptionText(id, text) }

    fun deleteCaption(id: ULong) {
        selectedCaption = null
        edit { deleteCaption(id) }
    }

    fun deleteCaptions() {
        selectedCaption = null
        edit { deleteCaptions() }
    }

    // ---- placement on the frame ----

    suspend fun placementOf(clip: ULong): boostlyte.vydra.core.Placement? =
        runCatching { engine.command { placement(clip) } }.getOrNull()

    suspend fun overlayPlacementsAtPlayhead(): List<Pair<ULong, boostlyte.vydra.core.Placement>> =
        runCatching { engine.command { overlayPlacements(playhead) } }.getOrDefault(emptyList())

    suspend fun hitTestOverlay(frameX: Double, frameY: Double, padPx: Double): Pair<ULong, boostlyte.vydra.core.Placement>? =
        runCatching { engine.command { hitTestOverlay(playhead, frameX, frameY, padPx) } }.getOrNull()

    /** Move/scale/turn a clip smoothly: conflated real-time preview with one undo step per gesture. */
    fun setPlacement(clip: ULong, p: boostlyte.vydra.core.Placement, merge: Boolean, commit: Boolean = !merge) {
        if (!commit) draggingPlacement = true
        placementRequests.value = PlacementRequest(
            clip = clip,
            p = p,
            merge = merge,
            commit = commit,
            seq = ++placementSeq,
        )
    }

    fun commitPlacement(clip: ULong, p: boostlyte.vydra.core.Placement) {
        setPlacement(clip, p, merge = true, commit = true)
    }

    private suspend fun collectPlacementRequests() {
        placementRequests.filterNotNull().collect { req ->
            val freshRenderer = runCatching {
                engine.command {
                    setPlacement(req.clip, req.p.x, req.p.y, req.p.scale, req.p.rotation, req.merge)
                    renderer()
                }
            }.getOrNull()
            if (freshRenderer != null) {
                renderer = freshRenderer
            }
            if (req.commit) {
                draggingPlacement = false
                placementSettleJob?.cancel()
                refresh()
            } else {
                requestFrame(playhead, draft = true)
                placementSettleJob?.cancel()
                placementSettleJob = scope.launch {
                    delay(140)
                    if (placementRequests.value?.seq == req.seq) {
                        draggingPlacement = false
                        refresh()
                    }
                }
            }
        }
    }

    // ---- voice-over ----

    private var voiceStart = 0L

    fun requestMicrophone(onGranted: () -> Unit) = host.requestMicrophone(onGranted)

    fun tellUser(message: String) = host.tell(message)

    /** A recorder for a new take at the playhead, writing "Voiceover N.wav" into the project. */
    fun newVoiceRecorder(): VoiceRecorder? {
        stop()
        voiceStart = playhead
        val dir = project.mediaDir.apply { mkdirs() }
        var n = 1
        while (java.io.File(dir, "Voiceover $n.wav").exists()) n++
        return VoiceRecorder(java.io.File(dir, "Voiceover $n.wav"))
    }

    /** Put a finished take on an audio lane where it started. */
    fun finishVoiceover(r: VoiceRecorder, onAdded: (ULong) -> Unit) {
        val path = r.file.absolutePath
        val at = voiceStart
        scope.launch {
            try {
                if (r.frames < r.rate / 10) {
                    java.io.File(path).delete()
                } else {
                    val ids = engine.command {
                        setPlayhead(at)
                        addAudio(listOf(path))
                    }
                    ids.firstOrNull()?.let(onAdded)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                host.tell(e.userMessage)
            }
            refresh()
        }
    }

    fun discardTakes(ids: List<ULong>) = edit { ids.forEach { runCatching { deleteClip(it) } } }

    fun closeEditor() {
        OfflineKokoroTts.trimMemory()
        host.close()
    }

    // ---- export ----

    fun export() {
        stop()
        cancelProxies()
        val d = duration
        if (d < frameTicks * 5) {
            host.tell("Add at least a few frames to the timeline to export.")
            return
        }
        host.export()
    }

    fun clipKindHasPicture(c: ClipInfo) = c.kind != ClipKind.AUDIO && c.kind != ClipKind.TEXT
}
