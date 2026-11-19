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

    fun addAudio(paths: List<String>): List<ULong> = synchronized(lock) {
        TimelineEdits.addAudio(store, paths).map { it.toULong() }
    }

    fun addBlank(): ULong = synchronized(lock) {
        TimelineEdits.addBlank(store).toULong()
    }

    fun addText(text: String): ULong? = synchronized(lock) {
        TimelineEdits.addText(store, text)?.toULong()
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

    fun freeze(clip: ULong): ULong = synchronized(lock) {
        TimelineEdits.freeze(store, clip.toLong()).toULong()
    }

    fun setVolume(clip: ULong, volume: Double, merge: Boolean) = synchronized(lock) {
        TimelineEdits.setVolume(store, clip.toLong(), volume, merge)
    }

    fun setMuted(clip: ULong, muted: Boolean) = synchronized(lock) {
        TimelineEdits.setMuted(store, clip.toLong(), muted)
    }

    fun setFades(clip: ULong, fadeIn: Long, fadeOut: Long) = synchronized(lock) {
        TimelineEdits.setFades(store, clip.toLong(), fadeIn, fadeOut)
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

    fun setOpacity(clip: ULong, opacity: Double, merge: Boolean, all: Boolean) = synchronized(lock) {
        TimelineEdits.setOpacity(store, clip.toLong(), opacity, merge, all)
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
