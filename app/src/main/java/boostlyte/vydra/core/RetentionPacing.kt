package boostlyte.vydra.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

data class BatchTransitionsResult(
    val transitionsCount: Int,
)

/**
 * Pure-Kotlin creator retention & B-roll pacing automations:
 * - Batch non-repeating Ken Burns motion across all main-track visual clips
 * - Batch seamless centered transitions across all main-track cuts
 * - Auto retention punch-in zoom keyframes (timed interval or beat-synced) for talking-head/static clips
 */
object RetentionPacing {
    private val TRANSITION_ROTATION = listOf("dissolve", "soft_wipe", "blur_dissolve", "zoom_in", "fade")

    fun applyBatchKenBurnsMain(store: ProjectStore, clear: Boolean = false): Int {
        val main = store.snapshot.videoLanes.firstOrNull()
            ?: throw MobileException("Add photos or videos to the main track first.")
        val visualClips = main.clips.filter { it.kind == ClipKind.IMAGE || it.kind == ClipKind.VIDEO }
        if (visualClips.isEmpty()) {
            throw MobileException("Add photos or videos to the main track first.")
        }

        var updated = 0
        store.recordEdit(if (clear) "Clear B-roll motion" else "Auto Ken Burns") { snap ->
            val m = snap.videoLanes.firstOrNull() ?: return@recordEdit
            var prev = ""
            m.clips.forEachIndexed { idx, c ->
                if (c.kind == ClipKind.IMAGE || c.kind == ClipKind.VIDEO) {
                    if (clear) {
                        if (c.motion.isNotEmpty()) {
                            c.motion = ""
                            updated++
                        }
                    } else {
                        val nextMotion = AutoAssemble.pickVariedKenBurns(idx, idx + 1, prev)
                        prev = nextMotion
                        c.motion = nextMotion
                        updated++
                    }
                }
            }
        }
        return updated
    }

    fun applyBatchTransitionsMain(
        store: ProjectStore,
        clear: Boolean = false,
        durationSec: Double = 0.35,
    ): BatchTransitionsResult {
        val main = store.snapshot.videoLanes.firstOrNull()
            ?: throw MobileException("Add at least two clips on the main track.")
        if (!clear && main.clips.size < 2) {
            throw MobileException("Add at least two clips on the main track to add transitions.")
        }

        var count = 0
        store.recordEdit(if (clear) "Clear transitions" else "Batch transitions") { snap ->
            val m = snap.videoLanes.firstOrNull() ?: return@recordEdit
            val oldRanges = m.clips.associate { it.id to (it.start to it.end) }
            m.transitions.clear()
            if (!clear && m.clips.size >= 2) {
                val fd = snap.frameDuration().coerceAtLeast(1L)
                val wanted = snap.snap((durationSec.coerceIn(0.15, 1.5) * TPS).roundToLong()).coerceAtLeast(fd * 2L)
                for (i in 0 until m.clips.size - 1) {
                    val left = m.clips[i]
                    val right = m.clips[i + 1]
                    val maxAllowed = snap.snap(min(left.duration, right.duration) / 2L)
                    if (maxAllowed >= fd * 2L && min(left.duration, right.duration) >= fd * 6L) {
                        val dur = min(wanted, maxAllowed)
                        m.transitions += TransitionRecord(
                            id = snap.allocId(),
                            preset = TRANSITION_ROTATION[i % TRANSITION_ROTATION.size],
                            from = left.id,
                            to = right.id,
                            start = right.start,
                            duration = dur,
                        )
                        count++
                    }
                }
            }
            TimelineEdits.rippleMain(snap)
            // Keep captions in lockstep with adjusted cut overlaps
            val ct = snap.captionTrack
            if (ct != null && ct.captions.isNotEmpty() && oldRanges.isNotEmpty()) {
                val newRanges = m.clips.associate { it.id to (it.start to it.end) }
                for (cap in ct.captions) {
                    val anchor = oldRanges.entries.firstOrNull { (_, r) -> cap.start >= r.first && cap.start < r.second }
                        ?: continue
                    val nr = newRanges[anchor.key] ?: continue
                    val delta = nr.first - anchor.value.first
                    cap.start = (cap.start + delta).coerceIn(nr.first, nr.second)
                    cap.duration = cap.duration.coerceAtMost((nr.second - cap.start).coerceAtLeast(1L))
                }
                ct.sort()
            }
        }
        return BatchTransitionsResult(count)
    }

    fun applyRetentionPunchZoom(
        store: ProjectStore,
        targetClipId: Long?,
        intervalSec: Double = 4.0,
        zoomScale: Double = 1.12,
        syncToBeats: Boolean = false,
        clear: Boolean = false,
    ): Int {
        val snapRead = store.snapshot
        val target = resolvePunchTargetClip(snapRead, targetClipId)
            ?: throw MobileException("Select or add a video or image clip first.")
        if (target.kind != ClipKind.VIDEO && target.kind != ClipKind.IMAGE) {
            throw MobileException("Punch-in zoom applies to video or image clips.")
        }

        if (clear) {
            store.recordEdit("Clear punch-in zooms") { snap ->
                val c = TimelineEdits.findClipOrThrow(snap, target.id).clip
                c.visualKeyframes.clear()
                c.scale = 1.0
            }
            return 0
        }

        val beatCuesRel: List<Long> = if (syncToBeats) {
            collectBeatOffsetsForRange(snapRead, target.start, target.end)
        } else {
            emptyList()
        }
        if (syncToBeats && beatCuesRel.isEmpty()) {
            throw MobileException("Add or auto-detect beat markers on an overlapping audio track first.")
        }

        val fd = snapRead.frameDuration().coerceAtLeast(1L)
        val cx = target.posX ?: (snapRead.width / 2.0)
        val cy = target.posY ?: (snapRead.height / 2.0)
        val keyframes = buildPunchZoomKeyframes(
            clipDuration = target.duration,
            frameDuration = fd,
            posX = cx,
            posY = cy,
            rotation = target.rotation,
            opacity = target.opacity,
            baseScale = 1.0,
            punchScale = zoomScale.coerceIn(1.04, 1.40),
            intervalSec = intervalSec,
            beatOffsetsRel = beatCuesRel,
        )
        if (keyframes.size < 2) {
            throw MobileException("Clip is too short for the selected punch-in interval.")
        }

        store.recordEdit("Retention punch zoom") { snap ->
            val c = TimelineEdits.findClipOrThrow(snap, target.id).clip
            c.scale = 1.0
            c.visualKeyframes.clear()
            c.visualKeyframes.addAll(keyframes)
        }
        return keyframes.size
    }

    internal fun buildPunchZoomKeyframes(
        clipDuration: Long,
        frameDuration: Long,
        posX: Double,
        posY: Double,
        rotation: Double,
        opacity: Double,
        baseScale: Double = 1.0,
        punchScale: Double = 1.12,
        intervalSec: Double = 4.0,
        beatOffsetsRel: List<Long> = emptyList(),
    ): List<VisualKeyframe> {
        val fd = frameDuration.coerceAtLeast(1L)
        if (clipDuration < (1.0 * TPS).toLong()) return emptyList()

        val cues = if (beatOffsetsRel.isNotEmpty()) {
            beatOffsetsRel
                .filter { it > (0.25 * TPS).toLong() && it < clipDuration - (0.25 * TPS).toLong() }
                .sorted()
        } else {
            val step = (intervalSec.coerceIn(1.5, 15.0) * TPS).roundToLong()
            val list = mutableListOf<Long>()
            var t = step
            while (t < clipDuration - (0.35 * TPS).toLong()) {
                list += t
                t += step
            }
            list
        }
        if (cues.isEmpty()) return emptyList()

        val rampTicks = max(fd * 3L, (0.14 * TPS).toLong())
        val out = mutableListOf<VisualKeyframe>()
        var zoomedIn = false
        var prevScale = baseScale
        out += VisualKeyframe(0L, posX, posY, baseScale, rotation, opacity)

        for (cue in cues) {
            val holdPoint = (cue - rampTicks / 2L).coerceAtLeast(out.last().timeOffsetTicks + fd)
            val arrivePoint = (cue + rampTicks / 2L).coerceAtMost(clipDuration - fd)
            if (arrivePoint <= holdPoint + fd) continue
            out += VisualKeyframe(holdPoint, posX, posY, prevScale, rotation, opacity)
            zoomedIn = !zoomedIn
            val nextScale = if (zoomedIn) punchScale else baseScale
            out += VisualKeyframe(arrivePoint, posX, posY, nextScale, rotation, opacity)
            prevScale = nextScale
        }
        if (out.last().timeOffsetTicks < clipDuration) {
            out += VisualKeyframe(clipDuration, posX, posY, prevScale, rotation, opacity)
        }
        return out
    }

    private fun resolvePunchTargetClip(snap: ProjectSnapshot, targetClipId: Long?): ClipRecord? {
        if (targetClipId != null) {
            val c = runCatching { TimelineEdits.findClipOrThrow(snap, targetClipId).clip }.getOrNull()
            if (c != null && (c.kind == ClipKind.VIDEO || c.kind == ClipKind.IMAGE)) return c
        }
        val main = snap.videoLanes.firstOrNull() ?: return null
        val atPlayhead = main.clips.firstOrNull {
            snap.playhead >= it.start && snap.playhead < it.end &&
                (it.kind == ClipKind.VIDEO || it.kind == ClipKind.IMAGE)
        }
        if (atPlayhead != null) return atPlayhead
        return main.clips
            .filter { it.kind == ClipKind.VIDEO || it.kind == ClipKind.IMAGE }
            .maxByOrNull { it.duration }
    }

    private fun collectBeatOffsetsForRange(snap: ProjectSnapshot, start: Long, end: Long): List<Long> {
        val raw = mutableListOf<Long>()
        for (lane in snap.audioLanes) {
            for (c in lane.clips) {
                for (bm in c.beatMarkers) {
                    val absTick = c.start + bm
                    if (absTick in start..end) raw += (absTick - start)
                }
            }
        }
        for (lane in snap.videoLanes) {
            for (c in lane.clips) {
                for (bm in c.beatMarkers) {
                    val absTick = c.start + bm
                    if (absTick in start..end) raw += (absTick - start)
                }
            }
        }
        val minSpacing = (0.8 * TPS).toLong()
        val dedup = mutableListOf<Long>()
        for (t in raw.sorted()) {
            if (dedup.isEmpty() || t - dedup.last() >= minSpacing) dedup += t
        }
        return dedup
    }
}
