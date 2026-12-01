package boostlyte.vydra.core

import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

enum class DuckPreset(val ratio: Double, val label: String) {
    SUBTLE(0.45, "Subtle 45%"),
    BALANCED(0.25, "Balanced 25%"),
    PODCAST(0.12, "Podcast 12%"),
}

enum class SilencePreset(
    val id: String,
    val label: String,
    val thresholdAmp: Float,
    val minSilenceSec: Double,
    val keepPadSec: Double,
) {
    TIGHT("tight", "Tight", 0.028f, 0.30, 0.06),
    BALANCED("balanced", "Balanced", 0.018f, 0.50, 0.08),
    GENTLE("gentle", "Gentle", 0.010f, 0.75, 0.10),
}

data class DuckResult(
    val duckedSegments: Int,
    val minVolume: Double,
)

data class SilenceAnalysis(
    val keepRegionsTicks: List<Pair<Long, Long>>,
    val pauseCount: Int,
    val savedTicks: Long,
    val originalDurationTicks: Long,
)

data class SilenceCutResult(
    val keptSegments: Int,
    val pausesRemoved: Int,
    val savedTicks: Long,
)

/**
 * Pure-Kotlin creator audio automations:
 * - Auto Audio Ducking: generates smooth attack/release volume keyframes on background music
 *   underneath overlapping voiceover, speech, or spoken video clips.
 * - Jump-Cut Silence Remover: detects silent pauses via streaming RMS envelope analysis and
 *   trims dead air cleanly while preserving breath padding and caption sync.
 */
object AudioAutomation {
    private const val HOP_SEC = 0.020
    private const val SCAN_RATE = 24_000

    fun autoDuckClip(
        store: ProjectStore,
        targetClipId: Long,
        duckRatio: Double = DuckPreset.BALANCED.ratio,
    ): DuckResult {
        val snapRead = store.snapshot
        val targetLoc = TimelineEdits.findClipOrThrow(snapRead, targetClipId)
        val target = targetLoc.clip
        val targetItem = snapRead.items[target.itemId]
        val canHoldAudio = target.kind == ClipKind.AUDIO ||
            (target.kind == ClipKind.VIDEO && targetItem?.hasAudio == true)
        if (!canHoldAudio) {
            throw MobileException("Select an audio or video track with sound to auto duck.")
        }
        if (target.duration <= 0L) {
            throw MobileException("Clip is too short to auto duck.")
        }

        val rawRegions = collectOverlappingSpeechRegions(snapRead, targetClipId, target.start, target.end)
        val mergedRegions = mergeIntervals(rawRegions, mergeGapTicks = (0.28 * TPS).toLong())
        if (mergedRegions.isEmpty()) {
            throw MobileException("No overlapping voiceover or speech audio found under this clip.")
        }

        val baseVol = if (target.volumeKeyframes.isEmpty()) {
            target.volume.coerceIn(0.05, 2.0)
        } else {
            // Preserve the user's highest un-ducked level or nominal volume
            max(target.volume, target.volumeKeyframes.maxOf { it.volume }).coerceIn(0.05, 2.0)
        }
        val cleanRatio = duckRatio.coerceIn(0.05, 0.85)
        val keyframes = buildDuckKeyframes(
            baseVolume = baseVol,
            duckRatio = cleanRatio,
            clipStart = target.start,
            clipDuration = target.duration,
            speechRegionsTimelineTicks = mergedRegions,
            attackTicks = (0.18 * TPS).toLong(),
            releaseTicks = (0.34 * TPS).toLong(),
        )

        store.recordEdit("Auto duck audio") { snap ->
            val cur = TimelineEdits.findClipOrThrow(snap, targetClipId).clip
            cur.volume = baseVol
            cur.volumeKeyframes.clear()
            cur.volumeKeyframes.addAll(keyframes)
        }
        return DuckResult(
            duckedSegments = mergedRegions.size,
            minVolume = (baseVol * cleanRatio).coerceIn(0.0, 2.0),
        )
    }

    fun analyzeSilence(
        store: ProjectStore,
        clipId: Long,
        preset: SilencePreset = SilencePreset.BALANCED,
    ): SilenceAnalysis {
        val snap = store.snapshot
        val loc = TimelineEdits.findClipOrThrow(snap, clipId)
        val c = loc.clip
        val item = snap.items[c.itemId]
        val isAudioCapable = c.kind == ClipKind.AUDIO || (c.kind == ClipKind.VIDEO && item?.hasAudio == true)
        if (!isAudioCapable || item == null || item.path.isBlank()) {
            throw MobileException("Silence removal requires an audio or video clip with sound.")
        }
        if (c.speedCurve.size >= 2) {
            throw MobileException("Reset the clip's speed curve before auto-removing silence.")
        }

        val spanTicks = SpeedCurveMath.sourceSpanTicksForClip(c.duration, c.speed, c.speedCurve).coerceAtLeast(1L)
        val energies = scanHopEnergies(item.path, SCAN_RATE, c.sourceIn, spanTicks)
            ?: throw MobileException("Could not read audio levels from this clip.")
        val rawAnalysis = computeKeepIntervalsFromRms(
            energies = energies,
            hopSec = HOP_SEC,
            clipDurationTicks = c.duration,
            thresholdAmp = preset.thresholdAmp,
            minSilenceSec = preset.minSilenceSec,
            keepPadSec = preset.keepPadSec,
        )
        // Snap kept regions to project frame boundaries and drop tiny sub-frame fragments
        val fd = snap.frameDuration().coerceAtLeast(1L)
        val minKeep = max(fd * 2L, (0.12 * TPS).toLong())
        val snapped = ArrayList<Pair<Long, Long>>(rawAnalysis.keepRegionsTicks.size)
        for ((s, e) in rawAnalysis.keepRegionsTicks) {
            val rs = snap.snap(s).coerceIn(0L, c.duration)
            val re = snap.snapNearest(e).coerceIn(rs, c.duration)
            if (re - rs >= minKeep) {
                if (snapped.isNotEmpty() && rs <= snapped.last().second + fd) {
                    snapped[snapped.lastIndex] = snapped.last().first to max(snapped.last().second, re)
                } else {
                    snapped += rs to re
                }
            }
        }
        if (snapped.isEmpty()) {
            return SilenceAnalysis(
                keepRegionsTicks = listOf(0L to c.duration),
                pauseCount = 0,
                savedTicks = 0L,
                originalDurationTicks = c.duration,
            )
        }
        val keptTotal = snapped.sumOf { (s, e) -> (e - s).coerceAtLeast(0L) }
        val saved = (c.duration - keptTotal).coerceAtLeast(0L)
        val pauseCount = countSilenceGaps(snapped, c.duration, minSilenceTicks = (preset.minSilenceSec * TPS).toLong())
        return SilenceAnalysis(
            keepRegionsTicks = snapped,
            pauseCount = if (saved > fd * 2L) max(1, pauseCount) else 0,
            savedTicks = if (saved > fd * 2L) saved else 0L,
            originalDurationTicks = c.duration,
        )
    }

    fun applySilenceRemoval(
        store: ProjectStore,
        clipId: Long,
        preset: SilencePreset = SilencePreset.BALANCED,
    ): SilenceCutResult {
        val analysis = analyzeSilence(store, clipId, preset)
        if (analysis.pauseCount == 0 || analysis.savedTicks <= 0L) {
            throw MobileException("No long silent pauses found with ${preset.label} sensitivity.")
        }
        val keep = analysis.keepRegionsTicks
        var keptCount = 0

        store.recordEdit("Remove silence") { snap ->
            val loc = TimelineEdits.findClipOrThrow(snap, clipId)
            val orig = loc.clip
            val fd = snap.frameDuration().coerceAtLeast(1L)
            val speedAbs = abs(orig.speed).coerceIn(TimelineEdits.MIN_SPEED, TimelineEdits.MAX_SPEED)
            val origStart = orig.start
            val origEnd = orig.end

            val newClips = ArrayList<ClipRecord>(keep.size)
            var cursor = origStart
            for ((idx, pair) in keep.withIndex()) {
                val segRelStart = pair.first.coerceIn(0L, orig.duration)
                val segRelEnd = pair.second.coerceIn(segRelStart, orig.duration)
                val segDur = snap.snap(segRelEnd - segRelStart).coerceAtLeast(fd)
                val newId = if (idx == 0) orig.id else snap.allocId()
                val segSourceIn = orig.sourceIn + (segRelStart * speedAbs).roundToLong()

                val segVolKfs = remapVolumeKeyframes(orig.volumeKeyframes, segRelStart, segDur)
                val segVisKfs = remapVisualKeyframes(orig.visualKeyframes, segRelStart, segDur)
                val segBeats = orig.beatMarkers
                    .filter { it in segRelStart..segRelEnd }
                    .map { (it - segRelStart).coerceIn(0L, segDur) }
                    .toMutableList()

                val copy = orig.copyDeep().copy(
                    id = newId,
                    start = cursor,
                    duration = segDur,
                    sourceIn = segSourceIn,
                    fadeIn = if (idx == 0) min(orig.fadeIn, segDur) else 0L,
                    fadeOut = if (idx == keep.lastIndex) min(orig.fadeOut, segDur) else 0L,
                    volumeKeyframes = segVolKfs,
                    visualKeyframes = segVisKfs,
                    beatMarkers = segBeats,
                )
                newClips += copy
                cursor += segDur
            }

            keptCount = newClips.size

            if (loc.isMain) {
                val main = snap.videoLanes.first()
                val idx = main.clips.indexOfFirst { it.id == orig.id }
                if (idx >= 0) {
                    main.clips.removeAt(idx)
                    main.clips.addAll(idx, newClips)
                }
                val lastNewId = newClips.last().id
                for (tr in main.transitions) {
                    if (tr.from == orig.id) tr.from = lastNewId
                }
                TimelineEdits.rippleMain(snap)
                remapCaptionsForMainJumpCut(snap, origStart, origEnd, keep, newClips)
            } else if (loc.isVideo) {
                val lane = snap.videoLanes[loc.laneIndex]
                val idx = lane.clips.indexOfFirst { it.id == orig.id }
                if (idx >= 0) {
                    lane.clips.removeAt(idx)
                    lane.clips.addAll(idx, newClips)
                    lane.sort()
                }
            } else {
                val lane = snap.audioLanes[loc.laneIndex]
                val idx = lane.clips.indexOfFirst { it.id == orig.id }
                if (idx >= 0) {
                    lane.clips.removeAt(idx)
                    lane.clips.addAll(idx, newClips)
                    lane.sort()
                }
                // Keep captions aligned when trimming silence from a voiceover/speech audio track
                if (snap.items[orig.itemId]?.speech != null ||
                    orig.name.startsWith(TimelineEdits.VOICEOVER_PREFIX, ignoreCase = true) ||
                    snap.audioLanes.sumOf { it.clips.size } <= 2
                ) {
                    remapCaptionsWithinRange(snap, origStart, origEnd, keep, newClips)
                }
            }

            snap.selectedClip = newClips.firstOrNull()?.id
            snap.selectedTransition = null
        }

        return SilenceCutResult(
            keptSegments = keptCount,
            pausesRemoved = analysis.pauseCount,
            savedTicks = analysis.savedTicks,
        )
    }

    private fun collectOverlappingSpeechRegions(
        snap: ProjectSnapshot,
        targetClipId: Long,
        rangeStart: Long,
        rangeEnd: Long,
    ): List<Pair<Long, Long>> {
        val regions = mutableListOf<Pair<Long, Long>>()
        val targetItem = TimelineEdits.findClipOrThrow(snap, targetClipId).let { snap.items[it.clip.itemId] }
        val targetIsSpeech = targetItem?.speech != null

        // 1. Saved caption/transcript timings are ideal when ducking background music
        val ct = snap.captionTrack
        if (ct != null && !targetIsSpeech) {
            val words = ct.transcript?.allWords().orEmpty()
            if (words.isNotEmpty()) {
                for (w in words) {
                    val ws = (w.startSec * TPS).roundToLong()
                    val we = max(ws + (0.08 * TPS).toLong(), (w.endSec * TPS).roundToLong())
                    if (we > rangeStart && ws < rangeEnd) {
                        regions += max(rangeStart, ws) to min(rangeEnd, we)
                    }
                }
            } else {
                for (cap in ct.captions) {
                    if (cap.end > rangeStart && cap.start < rangeEnd) {
                        regions += max(rangeStart, cap.start) to min(rangeEnd, cap.end)
                    }
                }
            }
        }

        // 2. Also scan other audible clips (voiceovers, TTS, or talking-head video clips)
        val otherClips = mutableListOf<Pair<ClipRecord, Boolean>>() // clip to isLikelySpeech
        for (lane in snap.audioLanes) {
            for (c in lane.clips) {
                if (c.id == targetClipId || c.muted || c.volume <= 0.01) continue
                if (c.end <= rangeStart || c.start >= rangeEnd) continue
                val item = snap.items[c.itemId] ?: continue
                if (item.path.isBlank()) continue
                val isVoice = item.speech != null ||
                    c.name.startsWith(TimelineEdits.VOICEOVER_PREFIX, ignoreCase = true) ||
                    c.name.contains("kokoro", ignoreCase = true)
                otherClips += c to isVoice
            }
        }
        for (lane in snap.videoLanes) {
            for (c in lane.clips) {
                if (c.id == targetClipId || c.muted || c.volume <= 0.01) continue
                if (c.end <= rangeStart || c.start >= rangeEnd) continue
                val item = snap.items[c.itemId] ?: continue
                if (c.kind == ClipKind.VIDEO && item.hasAudio && item.path.isNotBlank()) {
                    otherClips += c to true
                }
            }
        }

        val voiceOnly = otherClips.filter { it.second }.map { it.first }
        val candidates = if (voiceOnly.isNotEmpty()) voiceOnly else otherClips.map { it.first }
        for (vc in candidates) {
            val item = snap.items[vc.itemId] ?: continue
            val srcSpan = SpeedCurveMath.sourceSpanTicksForClip(vc.duration, vc.speed, vc.speedCurve).coerceAtLeast(1L)
            val energies = scanHopEnergies(item.path, SCAN_RATE, vc.sourceIn, srcSpan)
            if (energies != null) {
                val active = detectActiveIntervalsFromRms(
                    energies = energies,
                    hopSec = HOP_SEC,
                    startTick = vc.start,
                    clipEndTick = vc.end,
                    threshold = 0.016f,
                    mergeGapSec = 0.28,
                    padSec = 0.06,
                )
                for ((s, e) in active) {
                    if (e > rangeStart && s < rangeEnd) {
                        regions += max(rangeStart, s) to min(rangeEnd, e)
                    }
                }
            } else if (vc.end > rangeStart && vc.start < rangeEnd) {
                // Fallback to full clip span if waveform unreadable
                regions += max(rangeStart, vc.start) to min(rangeEnd, vc.end)
            }
        }
        return regions
    }

    internal fun scanHopEnergies(
        path: String,
        sampleRate: Int,
        sourceInTicks: Long,
        sourceSpanTicks: Long,
    ): FloatArray? {
        if (path.isBlank() || sourceSpanTicks <= 0L) return null
        val rate = sampleRate.coerceIn(8000, 192_000)
        val hopFrames = (rate * HOP_SEC).toInt().coerceAtLeast(160)
        val startFrame = ((sourceInTicks.toDouble() / TPS) * rate).roundToLong().coerceAtLeast(0L)
        val totalSrcFrames = ((sourceSpanTicks.toDouble() / TPS) * rate).roundToLong().coerceAtLeast(hopFrames.toLong())
        val windowCount = (totalSrcFrames / hopFrames).toInt().coerceIn(0, 90_000)
        if (windowCount < 2) return null

        val source = RenderCaches.getAudioSource(path, rate)
        if (source != null) {
            val energies = FloatArray(windowCount)
            val chunkFrames = source.chunkFrames.toLong().coerceAtLeast(1L)
            var cachedIdx = -1L
            var cachedChunk: FloatArray? = null
            var readAnySample = false

            for (w in 0 until windowCount) {
                val f0 = startFrame + w.toLong() * hopFrames
                var sumSq = 0.0
                var samples = 0
                var f = f0
                val fEnd = f0 + hopFrames
                while (f < fEnd) {
                    val ci = f / chunkFrames
                    if (ci != cachedIdx) {
                        cachedIdx = ci
                        cachedChunk = source.getChunk(ci)
                    }
                    val chunk = cachedChunk
                    if (chunk != null) {
                        val li = (f - ci * chunkFrames).toInt()
                        val validFrames = chunk.size / 2
                        if (li in 0 until validFrames) {
                            readAnySample = true
                            val mono = 0.5f * (chunk[li * 2] + chunk[li * 2 + 1])
                            sumSq += (mono * mono).toDouble()
                        }
                    }
                    samples++
                    f += 2L
                }
                energies[w] = if (samples > 0) sqrt(sumSq / samples).toFloat() else 0f
            }
            if (readAnySample) return energies
        }

        // Pure-Kotlin WAV fallback (works cleanly both on device and inside local JVM unit tests)
        val file = File(path)
        if (file.isFile && WavParser.isWaveFile(file)) {
            val decoded = runCatching { WavParser.decodeToStereoFloat(file.readBytes()) }.getOrNull() ?: return null
            val wavRate = decoded.first.coerceAtLeast(8000)
            val stereo = decoded.second
            val totalWavFrames = stereo.size / 2
            val wavHop = (wavRate * HOP_SEC).toInt().coerceAtLeast(80)
            val wavStart = ((sourceInTicks.toDouble() / TPS) * wavRate).roundToLong().coerceAtLeast(0L)
            val wavSpan = ((sourceSpanTicks.toDouble() / TPS) * wavRate).roundToLong().coerceAtLeast(wavHop.toLong())
            val wavWindows = (wavSpan / wavHop).toInt().coerceIn(0, 90_000)
            if (wavWindows < 2) return null
            val energies = FloatArray(wavWindows)
            for (w in 0 until wavWindows) {
                val f0 = (wavStart + w.toLong() * wavHop).toInt()
                val fEnd = min(totalWavFrames, f0 + wavHop)
                var sumSq = 0.0
                var count = 0
                var i = f0
                while (i < fEnd) {
                    val mono = 0.5f * (stereo[i * 2] + stereo[i * 2 + 1])
                    sumSq += (mono * mono).toDouble()
                    count++
                    i += 2
                }
                energies[w] = if (count > 0) sqrt(sumSq / count).toFloat() else 0f
            }
            return energies
        }

        return null
    }

    internal fun detectActiveIntervalsFromRms(
        energies: FloatArray,
        hopSec: Double,
        startTick: Long,
        clipEndTick: Long,
        threshold: Float = 0.016f,
        mergeGapSec: Double = 0.28,
        padSec: Double = 0.06,
    ): List<Pair<Long, Long>> {
        if (energies.isEmpty() || clipEndTick <= startTick) return emptyList()
        val raw = mutableListOf<Pair<Long, Long>>()
        var activeStart = -1
        val padTicks = (padSec * TPS).roundToLong()
        val spanTicks = clipEndTick - startTick
        val hopTicks = spanTicks.toDouble() / energies.size.toDouble()

        for (i in energies.indices) {
            val loud = energies[i] >= threshold
            if (loud && activeStart < 0) {
                activeStart = i
            } else if (!loud && activeStart >= 0) {
                val s = (startTick + (activeStart * hopTicks).roundToLong() - padTicks).coerceAtLeast(startTick)
                val e = (startTick + (i * hopTicks).roundToLong() + padTicks).coerceAtMost(clipEndTick)
                if (e > s) raw += s to e
                activeStart = -1
            }
        }
        if (activeStart >= 0) {
            val s = (startTick + (activeStart * hopTicks).roundToLong() - padTicks).coerceAtLeast(startTick)
            if (clipEndTick > s) raw += s to clipEndTick
        }
        return mergeIntervals(raw, (mergeGapSec * TPS).roundToLong())
    }

    internal fun computeKeepIntervalsFromRms(
        energies: FloatArray,
        hopSec: Double,
        clipDurationTicks: Long,
        thresholdAmp: Float,
        minSilenceSec: Double,
        keepPadSec: Double,
    ): SilenceAnalysis {
        if (energies.isEmpty() || clipDurationTicks <= 0L) {
            return SilenceAnalysis(listOf(0L to clipDurationTicks), 0, 0L, clipDurationTicks)
        }
        val active = BooleanArray(energies.size) { i -> energies[i] >= thresholdAmp }
        if (active.none { it }) {
            // Do not delete an entire track if no voice exceeded threshold
            return SilenceAnalysis(listOf(0L to clipDurationTicks), 0, 0L, clipDurationTicks)
        }

        val ticksPerHop = clipDurationTicks.toDouble() / energies.size.toDouble()
        val padHops = (keepPadSec / hopSec).roundToInt().coerceAtLeast(1)
        val minSilenceHops = (minSilenceSec / hopSec).roundToInt().coerceAtLeast(2)

        // Expand active mask by breath padding
        val padded = BooleanArray(energies.size)
        for (i in active.indices) {
            if (active[i]) {
                val lo = max(0, i - padHops)
                val hi = min(energies.lastIndex, i + padHops)
                for (k in lo..hi) padded[k] = true
            }
        }

        // Bridge short pauses (< minSilenceHops) so fast natural breaths aren't chopped
        var runStart = -1
        for (i in padded.indices) {
            if (!padded[i] && runStart < 0) {
                runStart = i
            } else if (padded[i] && runStart >= 0) {
                if (i - runStart < minSilenceHops) {
                    for (k in runStart until i) padded[k] = true
                }
                runStart = -1
            }
        }
        if (runStart >= 0 && (padded.size - runStart) < minSilenceHops) {
            for (k in runStart until padded.size) padded[k] = true
        }

        val regions = mutableListOf<Pair<Long, Long>>()
        var segStart = -1
        for (i in padded.indices) {
            if (padded[i] && segStart < 0) {
                segStart = i
            } else if (!padded[i] && segStart >= 0) {
                val s = (segStart * ticksPerHop).roundToLong().coerceIn(0L, clipDurationTicks)
                val e = (i * ticksPerHop).roundToLong().coerceIn(s, clipDurationTicks)
                if (e > s) regions += s to e
                segStart = -1
            }
        }
        if (segStart >= 0) {
            val s = (segStart * ticksPerHop).roundToLong().coerceIn(0L, clipDurationTicks)
            if (clipDurationTicks > s) regions += s to clipDurationTicks
        }

        if (regions.isEmpty()) {
            return SilenceAnalysis(listOf(0L to clipDurationTicks), 0, 0L, clipDurationTicks)
        }
        val kept = regions.sumOf { it.second - it.first }
        val saved = (clipDurationTicks - kept).coerceAtLeast(0L)
        val pauses = countSilenceGaps(regions, clipDurationTicks, (minSilenceSec * TPS).toLong())
        return SilenceAnalysis(regions, pauses, saved, clipDurationTicks)
    }

    private fun countSilenceGaps(
        regions: List<Pair<Long, Long>>,
        totalDur: Long,
        minSilenceTicks: Long,
    ): Int {
        if (regions.isEmpty()) return 0
        var gaps = 0
        if (regions.first().first >= minSilenceTicks / 2) gaps++
        for (i in 0 until regions.lastIndex) {
            if (regions[i + 1].first - regions[i].second > 0L) gaps++
        }
        if (totalDur - regions.last().second >= minSilenceTicks / 2) gaps++
        return gaps
    }

    internal fun mergeIntervals(
        intervals: List<Pair<Long, Long>>,
        mergeGapTicks: Long,
    ): List<Pair<Long, Long>> {
        if (intervals.isEmpty()) return emptyList()
        val sorted = intervals
            .filter { it.second > it.first }
            .sortedBy { it.first }
        if (sorted.isEmpty()) return emptyList()
        val out = mutableListOf(sorted.first())
        for (i in 1 until sorted.size) {
            val prev = out.last()
            val cur = sorted[i]
            if (cur.first <= prev.second + mergeGapTicks) {
                out[out.lastIndex] = prev.first to max(prev.second, cur.second)
            } else {
                out += cur
            }
        }
        return out
    }

    internal fun buildDuckKeyframes(
        baseVolume: Double,
        duckRatio: Double,
        clipStart: Long,
        clipDuration: Long,
        speechRegionsTimelineTicks: List<Pair<Long, Long>>,
        attackTicks: Long = (0.18 * TPS).toLong(),
        releaseTicks: Long = (0.34 * TPS).toLong(),
    ): List<VolumeKeyframe> {
        if (clipDuration <= 0L || speechRegionsTimelineTicks.isEmpty()) return emptyList()
        val base = baseVolume.coerceIn(0.0, 2.0)
        val ducked = (base * duckRatio.coerceIn(0.05, 0.95)).coerceIn(0.0, 2.0)

        // Convert speech regions to clip-relative offsets and merge any regions whose attack/release ramps overlap
        val relRegions = speechRegionsTimelineTicks.mapNotNull { (s, e) ->
            val rs = (s - clipStart).coerceIn(0L, clipDuration)
            val re = (e - clipStart).coerceIn(0L, clipDuration)
            if (re > rs) rs to re else null
        }
        val merged = mergeIntervals(relRegions, mergeGapTicks = attackTicks + releaseTicks)
        if (merged.isEmpty()) return emptyList()

        val raw = mutableListOf<VolumeKeyframe>()
        val firstStart = merged.first().first
        if (firstStart > attackTicks) {
            raw += VolumeKeyframe(0L, base)
        }
        for ((s, e) in merged) {
            val rampDownStart = (s - attackTicks).coerceAtLeast(0L)
            if (rampDownStart > 0L) {
                raw += VolumeKeyframe(rampDownStart, base)
            }
            raw += VolumeKeyframe(s, ducked)
            raw += VolumeKeyframe(e, ducked)
            val rampUpEnd = (e + releaseTicks).coerceAtMost(clipDuration)
            if (rampUpEnd > e) {
                raw += VolumeKeyframe(rampUpEnd, base)
            }
        }
        if (raw.last().timeOffsetTicks < clipDuration) {
            raw += VolumeKeyframe(clipDuration, raw.last().volume)
        }

        // Sort & collapse identical timestamps (prefer ducked if overlapping) and strip redundant middle flat points
        val sorted = raw.sortedBy { it.timeOffsetTicks }
        val dedup = mutableListOf<VolumeKeyframe>()
        for (kf in sorted) {
            val prev = dedup.lastOrNull()
            if (prev != null && abs(prev.timeOffsetTicks - kf.timeOffsetTicks) < (0.015 * TPS).toLong()) {
                dedup[dedup.lastIndex] = VolumeKeyframe(prev.timeOffsetTicks, min(prev.volume, kf.volume))
            } else {
                dedup += kf
            }
        }
        val clean = mutableListOf<VolumeKeyframe>()
        for (i in dedup.indices) {
            val cur = dedup[i]
            val prev = clean.lastOrNull()
            val next = dedup.getOrNull(i + 1)
            val isRedundantFlat = prev != null && next != null &&
                abs(prev.volume - cur.volume) < 0.005 &&
                abs(next.volume - cur.volume) < 0.005
            if (!isRedundantFlat) clean += cur
        }
        return clean
    }

    private fun remapVolumeKeyframes(
        src: List<VolumeKeyframe>,
        segRelStart: Long,
        segDur: Long,
    ): MutableList<VolumeKeyframe> {
        if (src.isEmpty()) return mutableListOf()
        val segRelEnd = segRelStart + segDur
        return src.filter { it.timeOffsetTicks in segRelStart..segRelEnd }
            .map { it.copy(timeOffsetTicks = (it.timeOffsetTicks - segRelStart).coerceIn(0L, segDur)) }
            .toMutableList()
    }

    private fun remapVisualKeyframes(
        src: List<VisualKeyframe>,
        segRelStart: Long,
        segDur: Long,
    ): MutableList<VisualKeyframe> {
        if (src.isEmpty()) return mutableListOf()
        val segRelEnd = segRelStart + segDur
        return src.filter { it.timeOffsetTicks in segRelStart..segRelEnd }
            .map { it.copy(timeOffsetTicks = (it.timeOffsetTicks - segRelStart).coerceIn(0L, segDur)) }
            .toMutableList()
    }

    private fun remapCaptionsWithinRange(
        snap: ProjectSnapshot,
        origStart: Long,
        origEnd: Long,
        keepRel: List<Pair<Long, Long>>,
        newClips: List<ClipRecord>,
    ) {
        val ct = snap.captionTrack ?: return
        if (ct.captions.isEmpty() || keepRel.size != newClips.size) return
        val updated = mutableListOf<CaptionRecord>()
        for (cap in ct.captions) {
            if (cap.end <= origStart || cap.start >= origEnd) {
                updated += cap
                continue
            }
            val relS = cap.start - origStart
            val relE = cap.end - origStart
            val (ns, keptS) = mapRelPoint(relS, keepRel, newClips)
            val (ne, keptE) = mapRelPoint(relE, keepRel, newClips)
            if ((keptS || keptE) && ne > ns) {
                cap.start = ns
                cap.duration = ne - ns
                updated += cap
            }
        }
        ct.captions.clear()
        ct.captions.addAll(updated)
        ct.sort()
    }

    private fun remapCaptionsForMainJumpCut(
        snap: ProjectSnapshot,
        origStart: Long,
        origEnd: Long,
        keepRel: List<Pair<Long, Long>>,
        newClips: List<ClipRecord>,
    ) {
        val ct = snap.captionTrack ?: return
        if (ct.captions.isEmpty() || keepRel.size != newClips.size) return
        val newEnd = newClips.last().end
        val totalShift = newEnd - origEnd
        val updated = mutableListOf<CaptionRecord>()
        for (cap in ct.captions) {
            when {
                cap.end <= origStart -> updated += cap
                cap.start >= origEnd -> {
                    cap.start = (cap.start + totalShift).coerceAtLeast(0L)
                    updated += cap
                }
                else -> {
                    val relS = (cap.start - origStart).coerceAtLeast(0L)
                    val relE = (cap.end - origStart).coerceAtMost(origEnd - origStart)
                    val (ns, keptS) = mapRelPoint(relS, keepRel, newClips)
                    val (ne, keptE) = mapRelPoint(relE, keepRel, newClips)
                    if ((keptS || keptE) && ne > ns) {
                        cap.start = ns
                        cap.duration = ne - ns
                        updated += cap
                    }
                }
            }
        }
        ct.captions.clear()
        ct.captions.addAll(updated)
        ct.sort()
    }

    private fun mapRelPoint(
        rel: Long,
        keepRel: List<Pair<Long, Long>>,
        newClips: List<ClipRecord>,
    ): Pair<Long, Boolean> {
        for (i in keepRel.indices) {
            val (ks, ke) = keepRel[i]
            val nc = newClips[i]
            if (rel <= ks) return nc.start to false
            if (rel in ks..ke) {
                val mapped = (nc.start + (rel - ks)).coerceIn(nc.start, nc.end)
                return mapped to true
            }
        }
        return newClips.last().end to false
    }
}
