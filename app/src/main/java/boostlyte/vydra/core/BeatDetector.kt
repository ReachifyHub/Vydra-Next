package boostlyte.vydra.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Pure-Kotlin rhythmic beat onset detector using local spectral/energy flux over 20 ms hops.
 */
object BeatDetector {
    private const val HOP_SEC = 0.020
    private const val MIN_BEAT_SPACING_SEC = 0.28
    private const val MAX_BEATS = 400

    fun detectBeatOffsets(
        path: String,
        sampleRate: Int,
        clipDurationTicks: Long,
        sourceInTicks: Long,
        uniformSpeed: Double,
        speedCurve: List<SpeedCurvePoint>,
    ): List<Long> {
        if (path.isBlank() || clipDurationTicks <= 0L) return emptyList()
        val rate = sampleRate.coerceIn(8000, 192_000)
        val audio = RenderCaches.getAudioSource(path, rate) ?: return emptyList()
        val hopFrames = (rate * HOP_SEC).toInt().coerceAtLeast(160)
        val sourceSpanTicks = SpeedCurveMath.sourceSpanTicksForClip(clipDurationTicks, uniformSpeed, speedCurve).coerceAtLeast(1L)
        val startFrame = ((sourceInTicks.toDouble() / TPS) * rate).roundToLong().coerceAtLeast(0L)
        val totalSrcFrames = ((sourceSpanTicks.toDouble() / TPS) * rate).roundToLong().coerceAtLeast(hopFrames.toLong())
        val windowCount = (totalSrcFrames / hopFrames).toInt().coerceIn(0, 60_000)
        if (windowCount < 4) return emptyList()

        val energies = FloatArray(windowCount)
        val chunkFrames = audio.chunkFrames.toLong().coerceAtLeast(1L)
        var cachedIdx = -1L
        var cachedChunk: FloatArray? = null

        for (w in 0 until windowCount) {
            val f0 = startFrame + w.toLong() * hopFrames
            var sumSq = 0.0
            var samples = 0
            // Subsample every 2 frames for fast, low-memory onset scanning on entry-level devices
            var f = f0
            val fEnd = f0 + hopFrames
            while (f < fEnd) {
                val ci = f / chunkFrames
                if (ci != cachedIdx) {
                    cachedIdx = ci
                    cachedChunk = audio.getChunk(ci)
                }
                val chunk = cachedChunk
                if (chunk != null) {
                    val li = (f - ci * chunkFrames).toInt()
                    val validFrames = chunk.size / 2
                    if (li in 0 until validFrames) {
                        val mono = 0.5f * (chunk[li * 2] + chunk[li * 2 + 1])
                        sumSq += (mono * mono).toDouble()
                    }
                }
                samples++
                f += 2L
            }
            energies[w] = if (samples > 0) sqrt(sumSq / samples).toFloat() else 0f
        }

        val onsetSourceSeconds = detectOnsetTimesFromEnergies(energies, HOP_SEC)
        val sourceSpanSec = sourceSpanTicks.toDouble() / TPS.toDouble()
        val out = ArrayList<Long>(min(onsetSourceSeconds.size, MAX_BEATS))
        for (srcOffsetSec in onsetSourceSeconds) {
            if (out.size >= MAX_BEATS) break
            val srcFrac = (srcOffsetSec / sourceSpanSec).coerceIn(0.0, 1.0)
            val timelineFrac = if (speedCurve.size >= 2) {
                timelineProgressForSourceProgress(srcFrac, speedCurve)
            } else {
                srcFrac
            }
            val relTick = (timelineFrac * clipDurationTicks.toDouble()).roundToLong().coerceIn(0L, clipDurationTicks)
            if (out.isEmpty() || relTick - out.last() >= (0.18 * TPS).toLong()) {
                out += relTick
            }
        }
        return out
    }

    /**
     * Pure helper: finds rhythmic peaks from hop RMS energy values.
     * Exposed as internal for fast JVM unit testing without MediaCodec.
     */
    internal fun detectOnsetTimesFromEnergies(energies: FloatArray, hopSec: Double = HOP_SEC): List<Double> {
        if (energies.size < 4) return emptyList()
        val globalPeak = energies.maxOrNull() ?: 0f
        if (globalPeak < 0.015f) return emptyList()

        val flux = FloatArray(energies.size)
        for (i in 1 until energies.size) {
            val prevMin = min(energies[i - 1], if (i >= 2) energies[i - 2] else energies[i - 1])
            flux[i] = max(0f, energies[i] - prevMin)
        }

        val halfWin = 8 // ~160ms local window on each side
        val minSpacingHops = (MIN_BEAT_SPACING_SEC / hopSec).toInt().coerceAtLeast(1)
        val out = ArrayList<Double>()
        var lastBeatHop = -minSpacingHops

        for (i in 2 until flux.size - 1) {
            val lo = max(0, i - halfWin)
            val hi = min(flux.lastIndex, i + halfWin)
            var sum = 0f
            for (k in lo..hi) sum += flux[k]
            val localMean = sum / (hi - lo + 1).toFloat()
            val threshold = max(globalPeak * 0.14f, localMean * 1.9f)

            val isLocalPeak = flux[i] > flux[i - 1] && flux[i] >= flux[i + 1]
            if (isLocalPeak && flux[i] > threshold && (i - lastBeatHop) >= minSpacingHops) {
                lastBeatHop = i
                out += i * hopSec
            }
        }
        return out
    }

    private fun timelineProgressForSourceProgress(targetSrcFrac: Double, curve: List<SpeedCurvePoint>): Double {
        if (curve.size < 2) return targetSrcFrac.coerceIn(0.0, 1.0)
        // Binary search on monotonic sourceProgressAtTimelineTick
        var lo = 0.0
        var hi = 1.0
        repeat(16) {
            val mid = 0.5 * (lo + hi)
            val s = SpeedCurveMath.sourceProgressAtTimelineTick((mid * 1_000_000L).roundToLong(), 1_000_000L, curve)
            if (s < targetSrcFrac) lo = mid else hi = mid
        }
        return 0.5 * (lo + hi)
    }
}
