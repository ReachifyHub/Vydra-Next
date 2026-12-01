package boostlyte.vydra.core

import java.io.File

class MobileSession {
    private val lock = Any()
    private val store = ProjectStore()

    fun start(dataDir: String) = synchronized(lock) {
        SpeechRuntime.dataRootDir = dataDir
        File(dataDir).mkdirs()
    }

    fun poll(): SessionStatus = synchronized(lock) {
        val msgs = store.pendingMessages.toList()
        store.pendingMessages.clear()
        SessionStatus(
            revision = store.revision.toULong(),
            dirty = store.dirty,
            canUndo = store.undoStack.isNotEmpty(),
            canRedo = store.redoStack.isNotEmpty(),
            undoLabel = store.undoStack.lastOrNull()?.label,
            redoLabel = store.redoStack.lastOrNull()?.label,
            messages = msgs,
        )
    }

    fun newProject(name: String, width: UInt, height: UInt, fps: UInt): TimelineInfo = synchronized(lock) {
        store.snapshot = store.newEmpty(name.ifBlank { "Untitled" }, width.toInt(), height.toInt(), fps.toInt())
        store.undoStack.clear()
        store.redoStack.clear()
        store.revision++
        store.dirty = false
        store.toTimelineInfo()
    }

    fun forgetHistory() = synchronized(lock) {
        store.undoStack.clear()
        store.redoStack.clear()
    }

    fun openProject(path: String): TimelineInfo = synchronized(lock) {
        store.loadFromFile(path)
        store.toTimelineInfo()
    }

    fun saveProject(path: String) = synchronized(lock) {
        store.saveToFile(path)
    }

    fun timeline(): TimelineInfo = synchronized(lock) {
        store.toTimelineInfo()
    }

    fun renderer(): Renderer = synchronized(lock) {
        Renderer(store.snapshot.copyDeep(), store.revision)
    }

    fun import(paths: List<String>): List<ImportedItem> = synchronized(lock) {
        TimelineEdits.importMedia(store, paths)
    }

    fun setProxyPath(itemId: ULong, proxyPath: String): Boolean = synchronized(lock) {
        store.updateProxyPath(itemId.toLong(), proxyPath)
    }

    fun videoItemsForProxy(): List<Pair<ULong, String>> = synchronized(lock) {
        store.snapshot.items.values
            .filter { it.kind == ClipKind.VIDEO && it.path.isNotEmpty() && (it.proxyPath.isEmpty() || !File(it.proxyPath).isFile) }
            .map { it.id.toULong() to it.path }
    }

    fun openClip(path: String): SequenceInfo = synchronized(lock) {
        TimelineEdits.openClip(store, path)
        sequenceInfoLocked()
    }

    fun sequenceInfo(): SequenceInfo = synchronized(lock) {
        sequenceInfoLocked()
    }

    private fun sequenceInfoLocked(): SequenceInfo {
        val s = store.snapshot
        return SequenceInfo(
            id = 1uL,
            name = s.name,
            width = s.width.toUInt(),
            height = s.height.toUInt(),
            rateNum = s.rateNum,
            rateDen = s.rateDen,
            duration = s.duration(),
            playhead = s.playhead,
        )
    }

    fun setPlayhead(time: Long): Long = synchronized(lock) {
        val clamped = time.coerceIn(0L, store.snapshot.duration().coerceAtLeast(0L))
        store.snapshot.playhead = clamped
        clamped
    }

    fun renderFrame(time: Long, maxSide: UInt): Frame {
        val r = renderer()
        return r.frame(time, maxSide, draft = false, cancel = null)
    }

    fun undo(): String? = synchronized(lock) { store.undo() }

    fun redo(): String? = synchronized(lock) { store.redo() }

    fun select(clip: ULong?) = synchronized(lock) {
        val id = clip?.toLong()
        if (id != null) TimelineEdits.findClipOrThrow(store.snapshot, id)
        store.snapshot.selectedClip = id
        if (id != null) store.snapshot.selectedTransition = null
        if (clip == null) store.snapshot.selectedTransition = null
        store.revision++
    }

    fun selectTransition(transition: ULong) = synchronized(lock) {
        val id = transition.toLong()
        val exists = store.snapshot.videoLanes.firstOrNull()?.transitions?.any { it.id == id } == true
        if (!exists) throw MobileException("Transition not found.")
        store.snapshot.selectedTransition = id
        store.snapshot.selectedClip = null
        store.revision++
    }

    fun addMedia(paths: List<String>): List<ULong> = synchronized(lock) {
        TimelineEdits.addMedia(store, paths).map { it.toULong() }
    }

    fun addOverlay(paths: List<String>): List<ULong> = synchronized(lock) {
        TimelineEdits.addOverlay(store, paths).map { it.toULong() }
    }

    fun switchTrack(clip: ULong) = synchronized(lock) {
        TimelineEdits.switchTrack(store, clip.toLong())
    }

    fun addAudio(paths: List<String>): List<ULong> = synchronized(lock) {
        TimelineEdits.addAudio(store, paths).map { it.toULong() }
    }

    fun addBlank(): ULong = synchronized(lock) {
        TimelineEdits.addBlank(store).toULong()
    }

    fun addText(text: String): ULong? = synchronized(lock) {
        TimelineEdits.addText(store, text)?.toULong()
    }

    fun addSticker(stickerId: String, color: UInt? = null): ULong = synchronized(lock) {
        TimelineEdits.addSticker(store, stickerId, color).toULong()
    }

    fun setSticker(clip: ULong, stickerId: String, color: UInt) = synchronized(lock) {
        TimelineEdits.setSticker(store, clip.toLong(), stickerId, color)
    }

    fun addAdjustmentClip(): ULong = synchronized(lock) {
        TimelineEdits.addAdjustmentClip(store).toULong()
    }

    fun toggleBeatMarker(clip: ULong, timeTicks: Long) = synchronized(lock) {
        TimelineEdits.toggleBeatMarker(store, clip.toLong(), timeTicks)
    }

    fun setBeatMarkers(clip: ULong, markers: List<Long>) = synchronized(lock) {
        TimelineEdits.setBeatMarkers(store, clip.toLong(), markers)
    }

    fun clearBeatMarkers(clip: ULong) = synchronized(lock) {
        TimelineEdits.clearBeatMarkers(store, clip.toLong())
    }

    fun setAudioEffect(clip: ULong, effect: AudioEqSettings, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setAudioEffect(store, clip.toLong(), effect, merge, all)
    }

    fun addSpeechFile(path: String, settings: SpeechSettings): ULong = synchronized(lock) {
        SpeechAndCaptions.addSpeechFile(store, path, settings).toULong()
    }

    fun speechSettings(clip: ULong): SpeechSettings? = synchronized(lock) {
        SpeechAndCaptions.speechSettings(store, clip.toLong())
    }

    fun editSpeechFile(clip: ULong, path: String, settings: SpeechSettings): ULong = synchronized(lock) {
        SpeechAndCaptions.editSpeechFile(store, clip.toLong(), path, settings).toULong()
    }

    fun prepareTimelineAudioForCaptions(
        projectId: String,
        outFilePath: String,
        forceWav: Boolean = false,
    ): SpeechAndCaptions.PreparedCaptionAudio =
        synchronized(lock) {
            SpeechAndCaptions.prepareTimelineAudioForCaptions(store, projectId, File(outFilePath), forceWav = forceWav)
        }

    fun applyOnlineCaptions(transcript: TranscriptData): Int = synchronized(lock) {
        SpeechAndCaptions.applyOnlineCaptions(store, transcript)
    }

    fun previewAutoAssemble(sceneMapText: String): AutoAssemblePreview = synchronized(lock) {
        AutoAssemble.previewAutoAssemble(store.snapshot, sceneMapText)
    }

    fun applyAutoAssemble(
        sceneMapText: String,
        applyKenBurns: Boolean = true,
        applyTransitions: Boolean = true,
    ): AutoAssembleResult = synchronized(lock) {
        AutoAssemble.applyAutoAssemble(store, sceneMapText, applyKenBurns, applyTransitions)
    }

    fun captionLook(): CaptionLook? = synchronized(lock) { SpeechAndCaptions.captionLook(store) }

    fun setCaptionLook(look: CaptionLook, merge: Boolean) = synchronized(lock) {
        SpeechAndCaptions.setCaptionLook(store, look, merge)
    }

    fun setCaptionText(caption: ULong, text: String) = synchronized(lock) {
        SpeechAndCaptions.setCaptionText(store, caption.toLong(), text)
    }

    fun deleteCaption(caption: ULong) = synchronized(lock) {
        SpeechAndCaptions.deleteCaption(store, caption.toLong())
    }

    fun deleteCaptions() = synchronized(lock) {
        SpeechAndCaptions.deleteCaptions(store)
    }

    fun split(clip: ULong): ULong = synchronized(lock) {
        TimelineEdits.split(store, clip.toLong()).toULong()
    }

    fun deleteClip(clip: ULong) = synchronized(lock) {
        TimelineEdits.deleteClip(store, clip.toLong())
    }

    fun duplicate(clip: ULong): ULong = synchronized(lock) {
        TimelineEdits.duplicate(store, clip.toLong()).toULong()
    }

    fun replace(clip: ULong, path: String) = synchronized(lock) {
        TimelineEdits.replace(store, clip.toLong(), path)
    }

    fun setSpeed(clip: ULong, speed: Double) = synchronized(lock) {
        TimelineEdits.setSpeed(store, clip.toLong(), speed)
    }

    fun setSpeedCurve(clip: ULong, points: List<SpeedCurvePoint>) = synchronized(lock) {
        TimelineEdits.setSpeedCurve(store, clip.toLong(), points)
    }

    fun freeze(clip: ULong): ULong = synchronized(lock) {
        TimelineEdits.freeze(store, clip.toLong()).toULong()
    }

    fun setVolume(clip: ULong, volume: Double, merge: Boolean) = synchronized(lock) {
        TimelineEdits.setVolume(store, clip.toLong(), volume, merge)
    }

    fun toggleVolumeKeyframe(clip: ULong, timeTicks: Long) = synchronized(lock) {
        TimelineEdits.toggleVolumeKeyframe(store, clip.toLong(), timeTicks)
    }

    fun clearVolumeKeyframes(clip: ULong) = synchronized(lock) {
        TimelineEdits.clearVolumeKeyframes(store, clip.toLong())
    }

    fun autoDuckClip(clip: ULong, duckRatio: Double): DuckResult = synchronized(lock) {
        AudioAutomation.autoDuckClip(store, clip.toLong(), duckRatio)
    }

    fun analyzeSilence(clip: ULong, preset: SilencePreset): SilenceAnalysis = synchronized(lock) {
        AudioAutomation.analyzeSilence(store, clip.toLong(), preset)
    }

    fun applySilenceRemoval(clip: ULong, preset: SilencePreset): SilenceCutResult = synchronized(lock) {
        AudioAutomation.applySilenceRemoval(store, clip.toLong(), preset)
    }

    fun applyBatchKenBurnsMain(clear: Boolean = false): Int = synchronized(lock) {
        RetentionPacing.applyBatchKenBurnsMain(store, clear)
    }

    fun applyBatchTransitionsMain(clear: Boolean = false, durationSec: Double = 0.35): BatchTransitionsResult = synchronized(lock) {
        RetentionPacing.applyBatchTransitionsMain(store, clear, durationSec)
    }

    fun applyRetentionPunchZoom(
        clip: ULong?,
        intervalSec: Double,
        zoomScale: Double,
        syncToBeats: Boolean,
        clear: Boolean,
    ): Int = synchronized(lock) {
        RetentionPacing.applyRetentionPunchZoom(
            store = store,
            targetClipId = clip?.toLong(),
            intervalSec = intervalSec,
            zoomScale = zoomScale,
            syncToBeats = syncToBeats,
            clear = clear,
        )
    }

    fun setMuted(clip: ULong, muted: Boolean) = synchronized(lock) {
        TimelineEdits.setMuted(store, clip.toLong(), muted)
    }

    fun setFades(clip: ULong, fadeIn: Long, fadeOut: Long) = synchronized(lock) {
        TimelineEdits.setFades(store, clip.toLong(), fadeIn, fadeOut)
    }

    fun setDenoise(clip: ULong, amount: Double, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setDenoise(store, clip.toLong(), amount, merge, all)
    }

    fun extractAudio(clip: ULong): ULong = synchronized(lock) {
        TimelineEdits.extractAudio(store, clip.toLong()).toULong()
    }

    fun setFilter(clip: ULong, filter: String, amount: Double, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setFilter(store, clip.toLong(), filter, amount, merge, all)
    }

    fun setEffect(clip: ULong, effect: String, amount: Double, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setEffect(store, clip.toLong(), effect, amount, merge, all)
    }

    fun setAdjust(clip: ULong, adjust: AdjustSettings, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setAdjust(store, clip.toLong(), adjust, merge, all)
    }

    fun setCrop(clip: ULong, crop: CropRect, merge: Boolean) = synchronized(lock) {
        TimelineEdits.setCrop(store, clip.toLong(), crop, merge)
    }

    fun setCanvasBg(bg: CanvasBgSettings, merge: Boolean) = synchronized(lock) {
        TimelineEdits.setCanvasBg(store, bg, merge)
    }

    fun setClipAnimation(clip: ULong, isIn: Boolean, animId: String, durationTicks: Long, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setClipAnimation(store, clip.toLong(), isIn, animId, durationTicks, merge, all)
    }

    fun setOpacity(clip: ULong, opacity: Double, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setOpacity(store, clip.toLong(), opacity, merge, all)
    }

    fun toggleVisualKeyframe(clip: ULong, timeTicks: Long) = synchronized(lock) {
        TimelineEdits.toggleVisualKeyframe(store, clip.toLong(), timeTicks)
    }

    fun clearVisualKeyframes(clip: ULong) = synchronized(lock) {
        TimelineEdits.clearVisualKeyframes(store, clip.toLong())
    }

    fun setMask(clip: ULong, mask: MaskSettings, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setMask(store, clip.toLong(), mask, merge, all)
    }

    fun setBlendMode(clip: ULong, mode: BlendModeKind, all: Boolean) = synchronized(lock) {
        TimelineEdits.setBlendMode(store, clip.toLong(), mode, all)
    }

    fun setChromaKey(clip: ULong, ck: ChromaKeySettings, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setChromaKey(store, clip.toLong(), ck, merge, all)
    }

    fun setFlip(clip: ULong, horizontal: Boolean, on: Boolean) = synchronized(lock) {
        TimelineEdits.setFlip(store, clip.toLong(), horizontal, on)
    }

    fun trim(clip: ULong, head: Boolean, delta: Long): Long = synchronized(lock) {
        TimelineEdits.trim(store, clip.toLong(), head, delta)
    }

    fun reorder(clip: ULong, index: UInt) = synchronized(lock) {
        TimelineEdits.reorder(store, clip.toLong(), index.toInt())
    }

    fun moveClip(clip: ULong, index: Int, start: Long) = synchronized(lock) {
        TimelineEdits.moveClip(store, clip.toLong(), index, start)
    }

    fun setTransition(from: ULong?, to: ULong?, preset: String, seconds: Double, all: Boolean): ULong? = synchronized(lock) {
        TimelineEdits.setTransition(store, from?.toLong(), to?.toLong(), preset, seconds, all)?.toULong()
    }

    fun setTransitionDuration(transition: ULong, seconds: Double) = synchronized(lock) {
        TimelineEdits.setTransitionDuration(store, transition.toLong(), seconds)
    }

    fun maxTransition(from: ULong?, to: ULong?): Double = synchronized(lock) {
        TimelineEdits.maxTransition(store, from?.toLong(), to?.toLong())
    }

    fun setText(clip: ULong, text: String) = synchronized(lock) {
        TimelineEdits.setText(store, clip.toLong(), text)
    }

    fun textStyle(clip: ULong): TextStyle = synchronized(lock) {
        TimelineEdits.textStyle(store, clip.toLong())
    }

    fun setTextStyle(clip: ULong, style: TextStyle, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setTextStyle(store, clip.toLong(), style, merge, all)
    }

    fun textPresetStyle(clip: ULong, preset: String): TextStyle = synchronized(lock) {
        TimelineEdits.textPresetStyle(store, clip.toLong(), preset)
    }

    fun fonts(): List<String> = TimelineEdits.fonts()

    fun placement(clip: ULong): Placement = synchronized(lock) {
        TimelineEdits.placement(store, clip.toLong())
    }

    fun overlayPlacements(timeTicks: Long): List<Pair<ULong, Placement>> = synchronized(lock) {
        TimelineEdits.overlayPlacements(store, timeTicks).map { (id, pl) -> id.toULong() to pl }
    }

    fun hitTestOverlay(timeTicks: Long, frameX: Double, frameY: Double, padPx: Double): Pair<ULong, Placement>? = synchronized(lock) {
        TimelineEdits.hitTestOverlay(store, timeTicks, frameX, frameY, padPx)?.let { (id, pl) -> id.toULong() to pl }
    }

    fun setPlacement(clip: ULong, x: Double, y: Double, scale: Double, rotation: Double, merge: Boolean) = synchronized(lock) {
        TimelineEdits.setPlacement(store, clip.toLong(), x, y, scale, rotation, merge)
    }

    fun setAspect(num: UInt, den: UInt): TimelineInfo = synchronized(lock) {
        TimelineEdits.setAspect(store, num.toInt(), den.toInt())
    }

    fun exportPlan(settings: ExportSettings): ExportPlan = synchronized(lock) {
        VideoExporter.plan(store.snapshot, settings)
    }

    fun startExport(path: String, settings: ExportSettings): ULong = synchronized(lock) {
        VideoExporter.startExport(store, path, settings).toULong()
    }

    fun exportStatus(job: ULong): ExportStatus = VideoExporter.exportStatus(job.toLong())

    fun cancelExport(job: ULong) = VideoExporter.cancelExport(job.toLong())
}
