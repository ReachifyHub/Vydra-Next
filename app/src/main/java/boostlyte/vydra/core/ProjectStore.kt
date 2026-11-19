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
) {
    val end: Long get() = start + duration

    fun copyDeep(): ClipRecord = copy(textStyle = textStyle?.copy())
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
        val mediaDur = if (item?.kind == ClipKind.IMAGE || item?.kind == ClipKind.BLANK || item?.kind == ClipKind.TEXT) 0L else (item?.durationTicks ?: 0L)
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
                        .put("background", ct.look.background),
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
                val look = CaptionLook(
                    scale = jl?.optDouble("scale", 1.0) ?: 1.0,
                    position = CaptionPosition.valueOf(jl?.optString("position", "BOTTOM") ?: "BOTTOM"),
                    background = jl?.optBoolean("background", false) ?: false,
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
