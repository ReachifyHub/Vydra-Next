package boostlyte.vydra.core

import android.graphics.Paint
import android.graphics.Typeface
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import org.json.JSONArray
import org.json.JSONObject

data class MediaItemRecord(
    val id: Long,
    val name: String,
    val kind: ClipKind, // VIDEO, IMAGE, AUDIO, BLANK, TEXT
    val path: String = "",
    val proxyPath: String = "",
    val durationTicks: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val hasAudio: Boolean = false,
    val speech: SpeechSettings? = null,
)

data class ClipRecord(
    val id: Long,
    val itemId: Long,
    val kind: ClipKind,
    var start: Long,
    var duration: Long,
    var sourceIn: Long = 0L,
    var speed: Double = 1.0,
    var name: String = "",
    var text: String = "",
    var textStyle: TextStyle? = null,
    var muted: Boolean = false,
    var volume: Double = 1.0,
    var fadeIn: Long = 0L,
    var fadeOut: Long = 0L,
    var opacity: Double = 1.0,
    var mirrored: Boolean = false,
    var flipped: Boolean = false,
    var filter: String = "",
    var filterAmount: Double = 0.0,
    var effect: String = "",
    var effectAmount: Double = 0.0,
    // Placement in sequence frame pixels (null x/y means centered)
    var posX: Double? = null,
    var posY: Double? = null,
    var scale: Double = 1.0,
    var rotation: Double = 0.0,
    var frameHold: Long? = null,
    var audioClipId: Long? = null,
    var motion: String = "",
    var adjust: AdjustSettings = AdjustSettings(),
    var cropLeft: Double = 0.0,
    var cropTop: Double = 0.0,
    var cropRight: Double = 1.0,
    var cropBottom: Double = 1.0,
    var animIn: String = "",
    var animInDuration: Long = (0.5 * TPS).toLong(),
    var animOut: String = "",
    var animOutDuration: Long = (0.5 * TPS).toLong(),
    var denoise: Double = 0.0,
    val volumeKeyframes: MutableList<VolumeKeyframe> = mutableListOf(),
    val visualKeyframes: MutableList<VisualKeyframe> = mutableListOf(),
    val speedCurve: MutableList<SpeedCurvePoint> = mutableListOf(),
    var mask: MaskSettings = MaskSettings(),
    var blendMode: BlendModeKind = BlendModeKind.NORMAL,
    var chromaKey: ChromaKeySettings = ChromaKeySettings(),
    var stickerId: String = "",
    var stickerColor: UInt = 0xFFFD6C32u,
    val beatMarkers: MutableList<Long> = mutableListOf(),
    var audioEffect: AudioEqSettings = AudioEqSettings(),
) {
    val end: Long get() = start + duration

    fun copyDeep(): ClipRecord = copy(
        textStyle = textStyle?.copy(),
        adjust = adjust.copy(),
        volumeKeyframes = volumeKeyframes.toMutableList(),
        visualKeyframes = visualKeyframes.toMutableList(),
        speedCurve = speedCurve.toMutableList(),
        mask = mask.copy(),
        chromaKey = chromaKey.copy(),
        beatMarkers = beatMarkers.toMutableList(),
        audioEffect = audioEffect.copy(),
    )
}

data class TransitionRecord(
    val id: Long,
    val preset: String,
    var from: Long?,
    var to: Long?,
    var start: Long,
    var duration: Long,
) {
    fun copyDeep(): TransitionRecord = copy()
}

data class VideoLaneRecord(
    val id: Long,
    val clips: MutableList<ClipRecord> = mutableListOf(),
    val transitions: MutableList<TransitionRecord> = mutableListOf(),
) {
    fun end(): Long = clips.maxOfOrNull { it.end } ?: 0L
    fun sort() { clips.sortBy { it.start } }
    fun copyDeep(): VideoLaneRecord = VideoLaneRecord(
        id = id,
        clips = clips.map { it.copyDeep() }.toMutableList(),
        transitions = transitions.map { it.copyDeep() }.toMutableList(),
    )
}

data class AudioLaneRecord(
    val id: Long,
    val clips: MutableList<ClipRecord> = mutableListOf(),
) {
    fun sort() { clips.sortBy { it.start } }
    fun copyDeep(): AudioLaneRecord = AudioLaneRecord(
        id = id,
        clips = clips.map { it.copyDeep() }.toMutableList(),
    )
}

data class CaptionRecord(
    val id: Long,
    var start: Long,
    var duration: Long,
    var text: String,
) {
    val end: Long get() = start + duration
    fun copyDeep(): CaptionRecord = copy()
}

data class CaptionTrackRecord(
    val id: Long,
    var look: CaptionLook = CaptionLook(1.0, CaptionPosition.BOTTOM, false),
    val captions: MutableList<CaptionRecord> = mutableListOf(),
    var transcript: TranscriptData? = null,
) {
    fun sort() { captions.sortBy { it.start } }
    fun copyDeep(): CaptionTrackRecord = CaptionTrackRecord(
        id = id,
        look = look.copy(),
        captions = captions.map { it.copyDeep() }.toMutableList(),
        transcript = transcript?.copy(
            segments = transcript!!.segments.map { seg ->
                seg.copy(words = seg.words.toList())
            },
        ),
    )
}

data class ProjectSnapshot(
    var nextId: Long = 100L,
    var name: String = "Untitled",
    var width: Int = 1080,
    var height: Int = 1920,
    var rateNum: Long = 30L,
    var rateDen: Long = 1L,
    var sampleRate: Int = 48_000,
    var playhead: Long = 0L,
    var selectedClip: Long? = null,
    var selectedTransition: Long? = null,
    val items: MutableMap<Long, MediaItemRecord> = mutableMapOf(),
    val videoLanes: MutableList<VideoLaneRecord> = mutableListOf(),
    val audioLanes: MutableList<AudioLaneRecord> = mutableListOf(),
    var captionTrack: CaptionTrackRecord? = null,
    var canvasBg: CanvasBgSettings = CanvasBgSettings(),
) {
    fun allocId(): Long = nextId++

    fun frameDuration(): Long = (TPS * rateDen) / rateNum.coerceAtLeast(1L)

    fun snap(ticks: Long): Long {
        val fd = frameDuration().coerceAtLeast(1L)
        return (ticks.coerceAtLeast(0L) / fd) * fd
    }

    fun snapNearest(ticks: Long): Long {
        val fd = frameDuration().coerceAtLeast(1L)
        return ((ticks.toDouble() / fd).roundToLong()) * fd
    }

    fun duration(): Long {
        var maxEnd = 0L
        for (l in videoLanes) {
            for (c in l.clips) maxEnd = max(maxEnd, c.end)
        }
        for (l in audioLanes) {
            for (c in l.clips) maxEnd = max(maxEnd, c.end)
        }
        return maxEnd
    }

    fun copyDeep(): ProjectSnapshot {
        val out = ProjectSnapshot(
            nextId = nextId,
            name = name,
            width = width,
            height = height,
            rateNum = rateNum,
            rateDen = rateDen,
            sampleRate = sampleRate,
            playhead = playhead,
            selectedClip = selectedClip,
            selectedTransition = selectedTransition,
            captionTrack = captionTrack?.copyDeep(),
            canvasBg = canvasBg.copy(),
        )
        out.items.putAll(items)
        out.videoLanes.addAll(videoLanes.map { it.copyDeep() })
        out.audioLanes.addAll(audioLanes.map { it.copyDeep() })
        return out
    }
}

data class UndoEntry(
    val label: String,
    val mergeKey: String?,
    val before: ProjectSnapshot,
)

class ProjectStore {
    var snapshot: ProjectSnapshot = newEmpty("Vydra", 1080, 1920, 30)
    var revision: Long = 1L
    var dirty: Boolean = false
    val undoStack = mutableListOf<UndoEntry>()
    val redoStack = mutableListOf<UndoEntry>()
    val pendingMessages = mutableListOf<String>()

    fun newEmpty(name: String, width: Int, height: Int, fps: Int): ProjectSnapshot {
        val snap = ProjectSnapshot(
            nextId = 100L,
            name = name,
            width = width.coerceIn(16, 7680),
            height = height.coerceIn(16, 7680),
            rateNum = fps.coerceIn(1, 120).toLong(),
            rateDen = 1L,
        )
        snap.videoLanes += VideoLaneRecord(id = snap.allocId()) // V1 main track
        snap.audioLanes += AudioLaneRecord(id = snap.allocId()) // A2+ first audio lane
        return snap
    }

    fun recordEdit(label: String, mergeKey: String? = null, block: (ProjectSnapshot) -> Unit) {
        val prev = snapshot.copyDeep()
        block(snapshot)
        if (mergeKey != null && undoStack.lastOrNull()?.mergeKey == mergeKey) {
            // Keep existing undo snapshot so continuous slider/drag gesture collapses to one step
        } else {
            undoStack.add(UndoEntry(label, mergeKey, prev))
            if (undoStack.size > 100) undoStack.removeAt(0)
        }
        redoStack.clear()
        revision++
        dirty = true
    }

    fun undo(): String? {
        val entry = undoStack.removeLastOrNull() ?: return null
        redoStack.add(UndoEntry(entry.label, null, snapshot.copyDeep()))
        snapshot = entry.before
        revision++
        dirty = true
        return entry.label
    }

    fun redo(): String? {
        val entry = redoStack.removeLastOrNull() ?: return null
        undoStack.add(UndoEntry(entry.label, null, snapshot.copyDeep()))
        snapshot = entry.before
        revision++
        dirty = true
        return entry.label
    }

    fun updateProxyPath(itemId: Long, proxyPath: String): Boolean {
        val cur = snapshot.items[itemId] ?: return false
        if (cur.proxyPath == proxyPath) return false
        snapshot.items[itemId] = cur.copy(proxyPath = proxyPath)
        for (entry in undoStack) {
            entry.before.items[itemId]?.let { entry.before.items[itemId] = it.copy(proxyPath = proxyPath) }
        }
        for (entry in redoStack) {
            entry.before.items[itemId]?.let { entry.before.items[itemId] = it.copy(proxyPath = proxyPath) }
        }
        revision++
        dirty = true
        return true
    }

    fun findClip(clipId: Long): ClipLocation? {
        for ((vi, lane) in snapshot.videoLanes.withIndex()) {
            val c = lane.clips.firstOrNull { it.id == clipId }
            if (c != null) return ClipLocation(isVideo = true, laneIndex = vi, clip = c)
        }
        for ((ai, lane) in snapshot.audioLanes.withIndex()) {
            val c = lane.clips.firstOrNull { it.id == clipId }
            if (c != null) return ClipLocation(isVideo = false, laneIndex = ai, clip = c)
        }
        return null
    }

    fun toTimelineInfo(): TimelineInfo {
        val s = snapshot
        val lanes = mutableListOf<LaneInfo>()
        // Top to bottom: overlays highest first, then main (0), then audio (-1, -2...)
        for (i in s.videoLanes.indices.reversed()) {
            val l = s.videoLanes[i]
            val kind = if (i == 0) LaneKind.MAIN else LaneKind.OVERLAY
            lanes.add(
                LaneInfo(
                    track = l.id.toULong(),
                    kind = kind,
                    index = i,
                    clips = l.clips.map { toClipInfo(it, isAudioLane = false) },
                )
            )
        }
        for ((i, l) in s.audioLanes.withIndex()) {
            if (l.clips.isEmpty()) continue
            lanes.add(
                LaneInfo(
                    track = l.id.toULong(),
                    kind = LaneKind.AUDIO,
                    index = -(i + 1),
                    clips = l.clips.map { toClipInfo(it, isAudioLane = true) },
                )
            )
        }
        val mainTransitions = s.videoLanes.firstOrNull()?.transitions.orEmpty().map { tr ->
            TransitionInfo(
                id = tr.id.toULong(),
                preset = tr.preset,
                from = tr.from?.toULong(),
                to = tr.to?.toULong(),
                start = tr.start,
                duration = tr.duration,
            )
        }
        val caps = s.captionTrack?.captions.orEmpty().map { c ->
            CaptionInfo(id = c.id.toULong(), start = c.start, duration = c.duration, text = c.text)
        }
        val transcript = s.captionTrack?.transcript
        val wordCount = transcript?.allWords()?.size ?: 0
        return TimelineInfo(
            revision = revision.toULong(),
            width = s.width.toUInt(),
            height = s.height.toUInt(),
            rateNum = s.rateNum,
            rateDen = s.rateDen,
            duration = s.duration(),
            playhead = s.playhead,
            lanes = lanes,
            transitions = mainTransitions,
            selected = s.selectedClip?.toULong(),
            selectedTransition = s.selectedTransition?.toULong(),
            captions = caps,
            hasTranscriptTimestamps = caps.isNotEmpty() && wordCount > 0,
            transcriptWordCount = wordCount,
            transcriptLanguage = transcript?.language.orEmpty(),
            canvasBg = s.canvasBg,
        )
    }

    private fun toClipInfo(c: ClipRecord, isAudioLane: Boolean): ClipInfo {
        val item = snapshot.items[c.itemId]
        val path = item?.path.orEmpty()
        val missing = path.isNotEmpty() && !File(path).exists()
        val kind = when {
            missing -> ClipKind.MISSING
            isAudioLane -> ClipKind.AUDIO
            else -> c.kind
        }
        val name = c.name.ifBlank { item?.name.orEmpty() }
        val text = when (kind) {
            ClipKind.TEXT -> c.text
            ClipKind.AUDIO -> item?.speech?.text.orEmpty()
            else -> ""
        }
        val mediaDur = if (
            item?.kind == ClipKind.IMAGE ||
            item?.kind == ClipKind.BLANK ||
            item?.kind == ClipKind.TEXT ||
            item?.kind == ClipKind.STICKER ||
            item?.kind == ClipKind.ADJUSTMENT
        ) 0L else (item?.durationTicks ?: 0L)
        val hasAudio = !missing && (isAudioLane || (item?.hasAudio == true))
        return ClipInfo(
            id = c.id.toULong(),
            item = c.itemId.toULong(),
            kind = kind,
            start = c.start,
            duration = c.duration,
            sourceIn = c.sourceIn,
            mediaDuration = mediaDur,
            speed = abs(c.speed),
            name = name,
            text = text,
            path = path,
            proxyPath = item?.proxyPath.orEmpty().takeIf { it.isNotEmpty() && File(it).isFile }.orEmpty(),
            mediaWidth = (item?.width ?: 0).coerceAtLeast(0).toUInt(),
            mediaHeight = (item?.height ?: 0).coerceAtLeast(0).toUInt(),
            hasAudio = hasAudio,
            muted = c.muted,
            volume = c.volume,
            fadeIn = c.fadeIn,
            fadeOut = c.fadeOut,
            opacity = c.opacity,
            mirrored = c.mirrored,
            flipped = c.flipped,
            filter = c.filter,
            filterAmount = c.filterAmount,
            effect = c.effect,
            effectAmount = c.effectAmount,
            voiceover = isAudioLane && name.startsWith(TimelineEdits.VOICEOVER_PREFIX),
            speech = isAudioLane && item?.speech != null,
            audioClip = if (!isAudioLane && hasAudio) c.audioClipId?.toULong() else null,
            adjust = c.adjust,
            crop = CropRect(c.cropLeft, c.cropTop, c.cropRight, c.cropBottom),
            animIn = c.animIn,
            animInDuration = c.animInDuration,
            animOut = c.animOut,
            animOutDuration = c.animOutDuration,
            denoise = c.denoise,
            volumeKeyframes = c.volumeKeyframes.toList(),
            visualKeyframes = c.visualKeyframes.toList(),
            speedCurve = c.speedCurve.toList(),
            mask = c.mask,
            blendMode = c.blendMode,
            chromaKey = c.chromaKey,
            stickerId = c.stickerId,
            stickerColor = c.stickerColor,
            beatMarkers = c.beatMarkers.toList(),
            audioEffect = c.audioEffect,
            motion = c.motion,
        )
    }

    fun defaultTextSize(w: Int, h: Int): Double = min(w, h).coerceAtLeast(1) * 0.13

    fun defaultTextStyle(): TextStyle = TextStyle(
        font = "Inter",
        fontStyle = "SemiBold",
        size = defaultTextSize(snapshot.width, snapshot.height),
        color = 0xFFFFFFFFu,
        background = null,
        stroke = null,
        shadow = false,
        align = TextAlign.CENTER,
        width = 1.0,
    )

    fun saveToFile(path: String) {
        val root = serializeSnapshot(snapshot)
        val file = File(path)
        file.parentFile?.mkdirs()
        val tmp = File(path + ".tmp")
        tmp.writeText(root.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(root.toString())
            tmp.delete()
        }
        dirty = false
    }

    fun loadFromFile(path: String) {
        val file = File(path)
        if (!file.isFile) throw MobileException("Project file not found.")
        val j = JSONObject(file.readText())
        snapshot = deserializeSnapshot(j)
        undoStack.clear()
        redoStack.clear()
        revision++
        dirty = false
    }

    companion object {
        fun serializeSnapshot(s: ProjectSnapshot): JSONObject {
            val j = JSONObject()
            j.put("version", 1)
            j.put("nextId", s.nextId)
            j.put("name", s.name)
            j.put("width", s.width)
            j.put("height", s.height)
            j.put("rateNum", s.rateNum)
            j.put("rateDen", s.rateDen)
            j.put("sampleRate", s.sampleRate)
            j.put("playhead", s.playhead)
            if (s.selectedClip != null) j.put("selectedClip", s.selectedClip)
            if (s.selectedTransition != null) j.put("selectedTransition", s.selectedTransition)

            val itemsArr = JSONArray()
            for (it in s.items.values) {
                val ji = JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("kind", it.kind.name)
                    .put("path", it.path)
                    .put("proxyPath", it.proxyPath)
                    .put("durationTicks", it.durationTicks)
                    .put("width", it.width)
                    .put("height", it.height)
                    .put("hasAudio", it.hasAudio)
                it.speech?.let { sp ->
                    ji.put(
                        "speech",
                        JSONObject()
                            .put("text", sp.text)
                            .put("voice", sp.voice)
                            .put("pace", sp.pace)
                            .put("pitch", sp.pitch),
                    )
                }
                itemsArr.put(ji)
            }
            j.put("items", itemsArr)

            val vArr = JSONArray()
            for (l in s.videoLanes) {
                val jl = JSONObject().put("id", l.id)
                val clips = JSONArray()
                l.clips.forEach { clips.put(serializeClip(it)) }
                jl.put("clips", clips)
                val trs = JSONArray()
                l.transitions.forEach { tr ->
                    val jt = JSONObject()
                        .put("id", tr.id)
                        .put("preset", tr.preset)
                        .put("start", tr.start)
                        .put("duration", tr.duration)
                    if (tr.from != null) jt.put("from", tr.from)
                    if (tr.to != null) jt.put("to", tr.to)
                    trs.put(jt)
                }
                jl.put("transitions", trs)
                vArr.put(jl)
            }
            j.put("videoLanes", vArr)

            val aArr = JSONArray()
            for (l in s.audioLanes) {
                val jl = JSONObject().put("id", l.id)
                val clips = JSONArray()
                l.clips.forEach { clips.put(serializeClip(it)) }
                jl.put("clips", clips)
                aArr.put(jl)
            }
            j.put("audioLanes", aArr)

            s.captionTrack?.let { ct ->
                val jct = JSONObject().put("id", ct.id)
                jct.put(
                    "look",
                    JSONObject()
                        .put("scale", ct.look.scale)
                        .put("position", ct.look.position.name)
                        .put("background", ct.look.background)
                        .put("style", ct.look.style.name)
                        .put("highlightColor", ct.look.highlightColor.toLong())
                        .put("textColor", ct.look.textColor.toLong()),
                )
                val jcaps = JSONArray()
                for (c in ct.captions) {
                    jcaps.put(
                        JSONObject()
                            .put("id", c.id)
                            .put("start", c.start)
                            .put("duration", c.duration)
                            .put("text", c.text),
                    )
                }
                jct.put("captions", jcaps)
                ct.transcript?.let { tr -> jct.put("transcript", serializeTranscript(tr)) }
                j.put("captionTrack", jct)
            }
            if (s.canvasBg.mode != CanvasBgMode.BLACK || s.canvasBg.color != 0xFF000000u) {
                j.put(
                    "canvasBg",
                    JSONObject()
                        .put("mode", s.canvasBg.mode.name)
                        .put("color", s.canvasBg.color.toLong())
                        .put("color2", s.canvasBg.color2.toLong())
                        .put("blur", s.canvasBg.blur),
                )
            }
            return j
        }

        private fun serializeTranscript(tr: TranscriptData): JSONObject {
            val jtr = JSONObject()
                .put("language", tr.language)
                .put("fullTranscript", tr.fullTranscript)
                .put("audioDurationSeconds", tr.audioDurationSeconds)
                .put("projectId", tr.projectId)
                .put("audioAssetId", tr.audioAssetId)
            if (tr.captionRecordId != null) jtr.put("captionRecordId", tr.captionRecordId)
            val segArr = JSONArray()
            for (seg in tr.segments) {
                val jseg = JSONObject()
                    .put("startSec", seg.startSec)
                    .put("endSec", seg.endSec)
                    .put("text", seg.text)
                val wArr = JSONArray()
                for (w in seg.words) {
                    wArr.put(
                        JSONObject()
                            .put("word", w.word)
                            .put("startSec", w.startSec)
                            .put("endSec", w.endSec),
                    )
                }
                jseg.put("words", wArr)
                segArr.put(jseg)
            }
            jtr.put("segments", segArr)
            return jtr
        }

        private fun deserializeTranscript(jtr: JSONObject): TranscriptData {
            val segs = mutableListOf<TranscriptSegment>()
            val segArr = jtr.optJSONArray("segments") ?: JSONArray()
            for (i in 0 until segArr.length()) {
                val js = segArr.optJSONObject(i) ?: continue
                val words = mutableListOf<TranscriptWord>()
                val wArr = js.optJSONArray("words") ?: JSONArray()
                for (k in 0 until wArr.length()) {
                    val jw = wArr.optJSONObject(k) ?: continue
                    val word = jw.optString("word", "").trim()
                    if (word.isEmpty()) continue
                    val start = jw.optDouble("startSec", 0.0)
                    val end = jw.optDouble("endSec", start)
                    words += TranscriptWord(word = word, startSec = start, endSec = max(start, end))
                }
                val startSec = js.optDouble("startSec", words.firstOrNull()?.startSec ?: 0.0)
                val endSec = js.optDouble("endSec", words.lastOrNull()?.endSec ?: startSec)
                segs += TranscriptSegment(
                    startSec = startSec,
                    endSec = max(startSec, endSec),
                    text = js.optString("text", ""),
                    words = words,
                )
            }
            return TranscriptData(
                language = jtr.optString("language", "en"),
                fullTranscript = jtr.optString("fullTranscript", ""),
                audioDurationSeconds = jtr.optDouble("audioDurationSeconds", 0.0),
                projectId = jtr.optString("projectId", ""),
                audioAssetId = jtr.optString("audioAssetId", ""),
                captionRecordId = if (jtr.has("captionRecordId") && !jtr.isNull("captionRecordId")) {
                    jtr.optString("captionRecordId", "").takeIf { it.isNotBlank() }
                } else null,
                segments = segs,
            )
        }

        private fun serializeClip(c: ClipRecord): JSONObject {
            val j = JSONObject()
                .put("id", c.id)
                .put("itemId", c.itemId)
                .put("kind", c.kind.name)
                .put("start", c.start)
                .put("duration", c.duration)
                .put("sourceIn", c.sourceIn)
                .put("speed", c.speed)
                .put("name", c.name)
                .put("text", c.text)
                .put("muted", c.muted)
                .put("volume", c.volume)
                .put("fadeIn", c.fadeIn)
                .put("fadeOut", c.fadeOut)
                .put("opacity", c.opacity)
                .put("mirrored", c.mirrored)
                .put("flipped", c.flipped)
                .put("filter", c.filter)
                .put("filterAmount", c.filterAmount)
                .put("effect", c.effect)
                .put("effectAmount", c.effectAmount)
                .put("scale", c.scale)
                .put("rotation", c.rotation)
            if (c.posX != null) j.put("posX", c.posX)
            if (c.posY != null) j.put("posY", c.posY)
            if (c.frameHold != null) j.put("frameHold", c.frameHold)
            if (c.audioClipId != null) j.put("audioClipId", c.audioClipId)
            if (c.motion.isNotEmpty()) j.put("motion", c.motion)
            c.textStyle?.let { st ->
                val jst = JSONObject()
                    .put("font", st.font)
                    .put("fontStyle", st.fontStyle)
                    .put("size", st.size)
                    .put("color", st.color.toLong())
                    .put("shadow", st.shadow)
                    .put("align", st.align.name)
                    .put("width", st.width)
                if (st.background != null) jst.put("background", st.background.toLong())
                if (st.stroke != null) jst.put("stroke", st.stroke.toLong())
                j.put("textStyle", jst)
            }
            if (!c.adjust.isIdentity) {
                val ja = JSONObject()
                    .put("brightness", c.adjust.brightness)
                    .put("contrast", c.adjust.contrast)
                    .put("saturation", c.adjust.saturation)
                    .put("highlights", c.adjust.highlights)
                    .put("shadows", c.adjust.shadows)
                    .put("temperature", c.adjust.temperature)
                    .put("tint", c.adjust.tint)
                    .put("sharpen", c.adjust.sharpen)
                    .put("vignette", c.adjust.vignette)
                    .put("fade", c.adjust.fade)
                    .put("grain", c.adjust.grain)
                j.put("adjust", ja)
            }
            if (c.cropLeft > 0.001 || c.cropTop > 0.001 || c.cropRight < 0.999 || c.cropBottom < 0.999) {
                j.put(
                    "crop",
                    JSONObject()
                        .put("left", c.cropLeft)
                        .put("top", c.cropTop)
                        .put("right", c.cropRight)
                        .put("bottom", c.cropBottom),
                )
            }
            if (c.animIn.isNotEmpty()) {
                j.put("animIn", c.animIn)
                j.put("animInDuration", c.animInDuration)
            }
            if (c.animOut.isNotEmpty()) {
                j.put("animOut", c.animOut)
                j.put("animOutDuration", c.animOutDuration)
            }
            if (c.denoise > 0.001) {
                j.put("denoise", c.denoise)
            }
            if (c.volumeKeyframes.isNotEmpty()) {
                val vkArr = JSONArray()
                for (kf in c.volumeKeyframes) {
                    vkArr.put(JSONObject().put("t", kf.timeOffsetTicks).put("v", kf.volume))
                }
                j.put("volumeKeyframes", vkArr)
            }
            if (c.visualKeyframes.isNotEmpty()) {
                val vkfArr = JSONArray()
                for (kf in c.visualKeyframes) {
                    vkfArr.put(
                        JSONObject()
                            .put("t", kf.timeOffsetTicks)
                            .put("x", kf.posX)
                            .put("y", kf.posY)
                            .put("s", kf.scale)
                            .put("r", kf.rotation)
                            .put("o", kf.opacity),
                    )
                }
                j.put("visualKeyframes", vkfArr)
            }
            if (c.speedCurve.size >= 2) {
                val scArr = JSONArray()
                for (pt in c.speedCurve) {
                    scArr.put(JSONObject().put("p", pt.pos).put("s", pt.speed))
                }
                j.put("speedCurve", scArr)
            }
            if (c.mask.shape != MaskShape.NONE) {
                j.put(
                    "mask",
                    JSONObject()
                        .put("shape", c.mask.shape.name)
                        .put("cx", c.mask.centerX)
                        .put("cy", c.mask.centerY)
                        .put("sx", c.mask.scaleX)
                        .put("sy", c.mask.scaleY)
                        .put("rot", c.mask.rotation)
                        .put("feather", c.mask.feather)
                        .put("cr", c.mask.cornerRadius)
                        .put("invert", c.mask.invert),
                )
            }
            if (c.blendMode != BlendModeKind.NORMAL) {
                j.put("blendMode", c.blendMode.name)
            }
            if (c.chromaKey.enabled) {
                j.put(
                    "chromaKey",
                    JSONObject()
                        .put("enabled", c.chromaKey.enabled)
                        .put("color", c.chromaKey.keyColor.toLong())
                        .put("sim", c.chromaKey.similarity)
                        .put("smooth", c.chromaKey.smoothness)
                        .put("spill", c.chromaKey.spill),
                )
            }
            if (c.stickerId.isNotEmpty()) {
                j.put("stickerId", c.stickerId)
                j.put("stickerColor", c.stickerColor.toLong())
            }
            if (c.beatMarkers.isNotEmpty()) {
                val bmArr = JSONArray()
                for (b in c.beatMarkers) bmArr.put(b)
                j.put("beatMarkers", bmArr)
            }
            if (c.audioEffect.isActive) {
                j.put(
                    "audioEffect",
                    JSONObject()
                        .put("preset", c.audioEffect.preset.name)
                        .put("bass", c.audioEffect.bassDb)
                        .put("mid", c.audioEffect.midDb)
                        .put("treble", c.audioEffect.trebleDb),
                )
            }
            return j
        }

        fun deserializeSnapshot(j: JSONObject): ProjectSnapshot {
            val s = ProjectSnapshot(
                nextId = j.optLong("nextId", 100L),
                name = j.optString("name", "Untitled"),
                width = j.optInt("width", 1080),
                height = j.optInt("height", 1920),
                rateNum = j.optLong("rateNum", 30L),
                rateDen = j.optLong("rateDen", 1L),
                sampleRate = j.optInt("sampleRate", 48_000),
                playhead = j.optLong("playhead", 0L),
                selectedClip = if (j.has("selectedClip")) j.optLong("selectedClip") else null,
                selectedTransition = if (j.has("selectedTransition")) j.optLong("selectedTransition") else null,
                canvasBg = j.optJSONObject("canvasBg")?.let { jbg ->
                    val mode = runCatching { CanvasBgMode.valueOf(jbg.optString("mode", "BLACK")) }.getOrDefault(CanvasBgMode.BLACK)
                    CanvasBgSettings(
                        mode = mode,
                        color = jbg.optLong("color", 0xFF000000L).toUInt(),
                        color2 = jbg.optLong("color2", 0xFF1A1A2EL).toUInt(),
                        blur = jbg.optDouble("blur", 0.5).coerceIn(0.05, 1.0),
                    )
                } ?: CanvasBgSettings(),
            )
            val itemsArr = j.optJSONArray("items") ?: JSONArray()
            for (i in 0 until itemsArr.length()) {
                val ji = itemsArr.getJSONObject(i)
                val sp = ji.optJSONObject("speech")?.let {
                    SpeechSettings(
                        text = it.optString("text", ""),
                        voice = it.optString("voice", "basic-female"),
                        pace = it.optDouble("pace", 1.0),
                        pitch = it.optInt("pitch", 0),
                    )
                }
                val item = MediaItemRecord(
                    id = ji.getLong("id"),
                    name = ji.optString("name", ""),
                    kind = ClipKind.valueOf(ji.optString("kind", "VIDEO")),
                    path = ji.optString("path", ""),
                    proxyPath = ji.optString("proxyPath", ""),
                    durationTicks = ji.optLong("durationTicks", 0L),
                    width = ji.optInt("width", 0),
                    height = ji.optInt("height", 0),
                    hasAudio = ji.optBoolean("hasAudio", false),
                    speech = sp,
                )
                s.items[item.id] = item
            }
            val vArr = j.optJSONArray("videoLanes") ?: JSONArray()
            for (i in 0 until vArr.length()) {
                val jl = vArr.getJSONObject(i)
                val clips = mutableListOf<ClipRecord>()
                val ca = jl.optJSONArray("clips") ?: JSONArray()
                for (k in 0 until ca.length()) clips.add(deserializeClip(ca.getJSONObject(k)))
                val trs = mutableListOf<TransitionRecord>()
                val ta = jl.optJSONArray("transitions") ?: JSONArray()
                for (k in 0 until ta.length()) {
                    val jt = ta.getJSONObject(k)
                    trs.add(
                        TransitionRecord(
                            id = jt.getLong("id"),
                            preset = jt.getString("preset"),
                            from = if (jt.has("from")) jt.optLong("from") else null,
                            to = if (jt.has("to")) jt.optLong("to") else null,
                            start = jt.getLong("start"),
                            duration = jt.getLong("duration"),
                        )
                    )
                }
                s.videoLanes.add(VideoLaneRecord(jl.getLong("id"), clips, trs))
            }
            if (s.videoLanes.isEmpty()) s.videoLanes.add(VideoLaneRecord(s.allocId()))

            val aArr = j.optJSONArray("audioLanes") ?: JSONArray()
            for (i in 0 until aArr.length()) {
                val jl = aArr.getJSONObject(i)
                val clips = mutableListOf<ClipRecord>()
                val ca = jl.optJSONArray("clips") ?: JSONArray()
                for (k in 0 until ca.length()) clips.add(deserializeClip(ca.getJSONObject(k)))
                s.audioLanes.add(AudioLaneRecord(jl.getLong("id"), clips))
            }
            if (s.audioLanes.isEmpty()) s.audioLanes.add(AudioLaneRecord(s.allocId()))

            j.optJSONObject("captionTrack")?.let { jct ->
                val jl = jct.optJSONObject("look")
                val capStyle = jl?.optString("style", "NONE")
                    ?.let { name -> runCatching { CaptionAnimStyle.valueOf(name) }.getOrNull() }
                    ?: CaptionAnimStyle.NONE
                val look = CaptionLook(
                    scale = jl?.optDouble("scale", 1.0) ?: 1.0,
                    position = CaptionPosition.valueOf(jl?.optString("position", "BOTTOM") ?: "BOTTOM"),
                    background = jl?.optBoolean("background", false) ?: false,
                    style = capStyle,
                    highlightColor = jl?.optLong("highlightColor", 0xFFFFD60AL)?.toUInt() ?: 0xFFFFD60Au,
                    textColor = jl?.optLong("textColor", 0xFFFFFFFFL)?.toUInt() ?: 0xFFFFFFFFu,
                )
                val caps = mutableListOf<CaptionRecord>()
                val jcaps = jct.optJSONArray("captions") ?: JSONArray()
                for (i in 0 until jcaps.length()) {
                    val jc = jcaps.getJSONObject(i)
                    caps.add(
                        CaptionRecord(
                            id = jc.getLong("id"),
                            start = jc.getLong("start"),
                            duration = jc.getLong("duration"),
                            text = jc.optString("text", ""),
                        )
                    )
                }
                val trData = jct.optJSONObject("transcript")?.let(::deserializeTranscript)
                s.captionTrack = CaptionTrackRecord(jct.getLong("id"), look, caps, trData)
            }
            return s
        }

        private fun deserializeClip(j: JSONObject): ClipRecord {
            val st = j.optJSONObject("textStyle")?.let { jst ->
                TextStyle(
                    font = jst.optString("font", "Inter"),
                    fontStyle = jst.optString("fontStyle", "SemiBold"),
                    size = jst.optDouble("size", 100.0),
                    color = jst.optLong("color", 0xFFFFFFFFL).toUInt(),
                    background = if (jst.has("background")) jst.optLong("background").toUInt() else null,
                    stroke = if (jst.has("stroke")) jst.optLong("stroke").toUInt() else null,
                    shadow = jst.optBoolean("shadow", false),
                    align = TextAlign.valueOf(jst.optString("align", "CENTER")),
                    width = jst.optDouble("width", 1.0),
                )
            }
            return ClipRecord(
                id = j.getLong("id"),
                itemId = j.getLong("itemId"),
                kind = ClipKind.valueOf(j.optString("kind", "VIDEO")),
                start = j.getLong("start"),
                duration = j.getLong("duration"),
                sourceIn = j.optLong("sourceIn", 0L),
                speed = j.optDouble("speed", 1.0),
                name = j.optString("name", ""),
                text = j.optString("text", ""),
                textStyle = st,
                muted = j.optBoolean("muted", false),
                volume = j.optDouble("volume", 1.0),
                fadeIn = j.optLong("fadeIn", 0L),
                fadeOut = j.optLong("fadeOut", 0L),
                opacity = j.optDouble("opacity", 1.0),
                mirrored = j.optBoolean("mirrored", false),
                flipped = j.optBoolean("flipped", false),
                filter = j.optString("filter", ""),
                filterAmount = j.optDouble("filterAmount", 0.0),
                effect = j.optString("effect", ""),
                effectAmount = j.optDouble("effectAmount", 0.0),
                posX = if (j.has("posX")) j.optDouble("posX") else null,
                posY = if (j.has("posY")) j.optDouble("posY") else null,
                scale = j.optDouble("scale", 1.0),
                rotation = j.optDouble("rotation", 0.0),
                frameHold = if (j.has("frameHold")) j.optLong("frameHold") else null,
                audioClipId = if (j.has("audioClipId")) j.optLong("audioClipId") else null,
                motion = j.optString("motion", ""),
                adjust = j.optJSONObject("adjust")?.let { ja ->
                    AdjustSettings(
                        brightness = ja.optDouble("brightness", 0.0),
                        contrast = ja.optDouble("contrast", 0.0),
                        saturation = ja.optDouble("saturation", 0.0),
                        highlights = ja.optDouble("highlights", 0.0),
                        shadows = ja.optDouble("shadows", 0.0),
                        temperature = ja.optDouble("temperature", 0.0),
                        tint = ja.optDouble("tint", 0.0),
                        sharpen = ja.optDouble("sharpen", 0.0),
                        vignette = ja.optDouble("vignette", 0.0),
                        fade = ja.optDouble("fade", 0.0),
                        grain = ja.optDouble("grain", 0.0),
                    )
                } ?: AdjustSettings(),
                cropLeft = j.optJSONObject("crop")?.optDouble("left", 0.0)?.coerceIn(0.0, 0.95) ?: 0.0,
                cropTop = j.optJSONObject("crop")?.optDouble("top", 0.0)?.coerceIn(0.0, 0.95) ?: 0.0,
                cropRight = j.optJSONObject("crop")?.optDouble("right", 1.0)?.coerceIn(0.05, 1.0) ?: 1.0,
                cropBottom = j.optJSONObject("crop")?.optDouble("bottom", 1.0)?.coerceIn(0.05, 1.0) ?: 1.0,
                animIn = j.optString("animIn", ""),
                animInDuration = j.optLong("animInDuration", (0.5 * TPS).toLong()).coerceAtLeast(0L),
                animOut = j.optString("animOut", ""),
                animOutDuration = j.optLong("animOutDuration", (0.5 * TPS).toLong()).coerceAtLeast(0L),
                denoise = j.optDouble("denoise", 0.0).coerceIn(0.0, 1.0),
                volumeKeyframes = mutableListOf<VolumeKeyframe>().apply {
                    val arr = j.optJSONArray("volumeKeyframes")
                    if (arr != null) {
                        for (k in 0 until arr.length()) {
                            val jk = arr.optJSONObject(k) ?: continue
                            add(VolumeKeyframe(jk.optLong("t", 0L).coerceAtLeast(0L), jk.optDouble("v", 1.0).coerceIn(0.0, 2.0)))
                        }
                        sortBy { it.timeOffsetTicks }
                    }
                },
                visualKeyframes = mutableListOf<VisualKeyframe>().apply {
                    val arr = j.optJSONArray("visualKeyframes")
                    if (arr != null) {
                        for (k in 0 until arr.length()) {
                            val jk = arr.optJSONObject(k) ?: continue
                            add(
                                VisualKeyframe(
                                    timeOffsetTicks = jk.optLong("t", 0L).coerceAtLeast(0L),
                                    posX = jk.optDouble("x", 540.0),
                                    posY = jk.optDouble("y", 960.0),
                                    scale = jk.optDouble("s", 1.0).coerceIn(0.1, 10.0),
                                    rotation = jk.optDouble("r", 0.0),
                                    opacity = jk.optDouble("o", 1.0).coerceIn(0.0, 1.0),
                                ),
                            )
                        }
                        sortBy { it.timeOffsetTicks }
                    }
                },
                speedCurve = mutableListOf<SpeedCurvePoint>().apply {
                    val arr = j.optJSONArray("speedCurve")
                    if (arr != null && arr.length() >= 2) {
                        val pts = mutableListOf<SpeedCurvePoint>()
                        for (k in 0 until arr.length()) {
                            val jp = arr.optJSONObject(k) ?: continue
                            pts.add(
                                SpeedCurvePoint(
                                    pos = jp.optDouble("p", 0.0).coerceIn(0.0, 1.0),
                                    speed = jp.optDouble("s", 1.0).coerceIn(SpeedCurveMath.MIN_SPEED, SpeedCurveMath.MAX_SPEED),
                                ),
                            )
                        }
                        if (pts.size >= 2) addAll(SpeedCurveMath.normalize(pts))
                    }
                },
                mask = j.optJSONObject("mask")?.let { jm ->
                    val shape = runCatching { MaskShape.valueOf(jm.optString("shape", "NONE")) }.getOrDefault(MaskShape.NONE)
                    MaskSettings(
                        shape = shape,
                        centerX = jm.optDouble("cx", 0.5).coerceIn(0.0, 1.0),
                        centerY = jm.optDouble("cy", 0.5).coerceIn(0.0, 1.0),
                        scaleX = jm.optDouble("sx", 0.7).coerceIn(0.04, 2.0),
                        scaleY = jm.optDouble("sy", 0.7).coerceIn(0.04, 2.0),
                        rotation = jm.optDouble("rot", 0.0),
                        feather = jm.optDouble("feather", 0.1).coerceIn(0.0, 1.0),
                        cornerRadius = jm.optDouble("cr", 0.15).coerceIn(0.0, 1.0),
                        invert = jm.optBoolean("invert", false),
                    )
                } ?: MaskSettings(),
                blendMode = runCatching { BlendModeKind.valueOf(j.optString("blendMode", "NORMAL")) }.getOrDefault(BlendModeKind.NORMAL),
                chromaKey = j.optJSONObject("chromaKey")?.let { jc ->
                    ChromaKeySettings(
                        enabled = jc.optBoolean("enabled", false),
                        keyColor = jc.optLong("color", 0xFF00D040L).toUInt(),
                        similarity = jc.optDouble("sim", 0.35).coerceIn(0.01, 1.0),
                        smoothness = jc.optDouble("smooth", 0.15).coerceIn(0.0, 1.0),
                        spill = jc.optDouble("spill", 0.35).coerceIn(0.0, 1.0),
                    )
                } ?: ChromaKeySettings(),
                stickerId = j.optString("stickerId", ""),
                stickerColor = j.optLong("stickerColor", 0xFFFD6C32L).toUInt(),
                beatMarkers = mutableListOf<Long>().apply {
                    val arr = j.optJSONArray("beatMarkers")
                    if (arr != null) {
                        for (k in 0 until arr.length()) {
                            val b = arr.optLong(k, -1L)
                            if (b >= 0L) add(b)
                        }
                        sort()
                    }
                },
                audioEffect = j.optJSONObject("audioEffect")?.let { ja ->
                    val preset = runCatching { VoiceEffectPreset.valueOf(ja.optString("preset", "NONE")) }.getOrDefault(VoiceEffectPreset.NONE)
                    AudioEqSettings(
                        preset = preset,
                        bassDb = ja.optDouble("bass", 0.0).coerceIn(-12.0, 12.0),
                        midDb = ja.optDouble("mid", 0.0).coerceIn(-12.0, 12.0),
                        trebleDb = ja.optDouble("treble", 0.0).coerceIn(-12.0, 12.0),
                    )
                } ?: AudioEqSettings(),
            )
        }
    }
}

data class ClipLocation(
    val isVideo: Boolean,
    val laneIndex: Int,
    val clip: ClipRecord,
) {
    val isMain: Boolean get() = isVideo && laneIndex == 0
}

object TextMeasureHelper {
    fun measureTextBox(text: String, style: TextStyle, frameWidth: Int): Pair<Float, Float> {
        val boxW = (frameWidth * style.width.coerceIn(0.1, 1.0)).toFloat().coerceAtLeast(10f)
        val sizePx = style.size.coerceIn(4.0, 2000.0).toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            typeface = resolveTypeface(style.font, style.fontStyle)
        }
        val lines = wrapText(text, paint, boxW)
        val fm = paint.fontMetrics
        val lineHeight = (fm.descent - fm.ascent) * 1.15f
        val maxLineW = lines.maxOfOrNull { paint.measureText(it) }?.coerceAtLeast(10f) ?: 10f
        val totalH = (lines.size.coerceAtLeast(1) * lineHeight).coerceAtLeast(sizePx)
        return maxLineW to totalH
    }

    fun wrapText(text: String, paint: Paint, maxWidth: Float): List<String> {
        val result = mutableListOf<String>()
        for (rawLine in text.split('\n')) {
            if (rawLine.isEmpty()) {
                result.add("")
                continue
            }
            val words = rawLine.split(' ')
            var cur = StringBuilder()
            for (word in words) {
                val cand = if (cur.isEmpty()) word else "$cur $word"
                if (paint.measureText(cand) <= maxWidth || cur.isEmpty()) {
                    cur = StringBuilder(cand)
                } else {
                    result.add(cur.toString())
                    cur = StringBuilder(word)
                }
            }
            if (cur.isNotEmpty()) result.add(cur.toString())
        }
        if (result.isEmpty()) result.add("")
        return result
    }

    fun resolveTypeface(font: String, fontStyle: String): Typeface {
        val bold = fontStyle.contains("Bold", true) || fontStyle.contains("SemiBold", true) || fontStyle.contains("Black", true)
        val italic = fontStyle.contains("Italic", true)
        val style = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val base = when {
            font.contains("Mono", true) -> Typeface.MONOSPACE
            font.contains("Serif", true) && !font.contains("Sans", true) -> Typeface.SERIF
            font.contains("Inter", true) || font.contains("Sans", true) -> Typeface.SANS_SERIF
            else -> Typeface.create(font, style)
        }
        return Typeface.create(base, style)
    }
}
