package boostlyte.vydra.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

data class SpeedCurvePreset(
    val id: String,
    val name: String,
    val points: List<SpeedCurvePoint>,
)

/**
 * Exact piecewise-linear Speed Curve time-warping math.
 * Control points are defined over normalized source position [pos] in 0.0..1.0 with instantaneous
 * playback rate [speed] in 0.1..10.0.
 */
object SpeedCurveMath {
    const val MIN_SPEED = 0.1
    const val MAX_SPEED = 8.0

    val PRESETS: List<SpeedCurvePreset> = listOf(
        SpeedCurvePreset(
            "normal",
            "Normal",
            listOf(SpeedCurvePoint(0.0, 1.0), SpeedCurvePoint(1.0, 1.0)),
        ),
        SpeedCurvePreset(
            "montage",
            "Montage",
            listOf(
                SpeedCurvePoint(0.0, 1.0),
                SpeedCurvePoint(0.25, 2.5),
                SpeedCurvePoint(0.55, 0.45),
                SpeedCurvePoint(0.82, 2.8),
                SpeedCurvePoint(1.0, 1.0),
            ),
        ),
        SpeedCurvePreset(
            "hero",
            "Hero",
            listOf(
                SpeedCurvePoint(0.0, 1.0),
                SpeedCurvePoint(0.28, 3.2),
                SpeedCurvePoint(0.45, 0.35),
                SpeedCurvePoint(0.70, 0.35),
                SpeedCurvePoint(0.85, 3.0),
                SpeedCurvePoint(1.0, 1.0),
            ),
        ),
        SpeedCurvePreset(
            "bullet",
            "Bullet",
            listOf(
                SpeedCurvePoint(0.0, 5.0),
                SpeedCurvePoint(0.25, 0.25),
                SpeedCurvePoint(0.75, 0.25),
                SpeedCurvePoint(1.0, 2.5),
            ),
        ),
        SpeedCurvePreset(
            "jump_cut",
            "Jump cut",
            listOf(
                SpeedCurvePoint(0.0, 1.0),
                SpeedCurvePoint(0.20, 4.0),
                SpeedCurvePoint(0.42, 0.8),
                SpeedCurvePoint(0.62, 4.0),
                SpeedCurvePoint(0.84, 0.8),
                SpeedCurvePoint(1.0, 1.0),
            ),
        ),
        SpeedCurvePreset(
            "flash_in",
            "Flash in",
            listOf(
                SpeedCurvePoint(0.0, 4.5),
                SpeedCurvePoint(0.35, 1.0),
                SpeedCurvePoint(1.0, 1.0),
            ),
        ),
        SpeedCurvePreset(
            "flash_out",
            "Flash out",
            listOf(
                SpeedCurvePoint(0.0, 1.0),
                SpeedCurvePoint(0.65, 1.0),
                SpeedCurvePoint(1.0, 4.5),
            ),
        ),
    )

    fun normalize(raw: List<SpeedCurvePoint>): List<SpeedCurvePoint> {
        if (raw.isEmpty()) return PRESETS.first().points
        val sorted = raw
            .map { SpeedCurvePoint(it.pos.coerceIn(0.0, 1.0), it.speed.coerceIn(MIN_SPEED, MAX_SPEED)) }
            .sortedBy { it.pos }
            .toMutableList()
        if (sorted.first().pos > 0.001) {
            sorted.add(0, SpeedCurvePoint(0.0, sorted.first().speed))
        } else {
            sorted[0] = sorted[0].copy(pos = 0.0)
        }
        if (sorted.last().pos < 0.999) {
            sorted.add(SpeedCurvePoint(1.0, sorted.last().speed))
        } else {
            sorted[sorted.lastIndex] = sorted.last().copy(pos = 1.0)
        }
        // Collapse nearly-identical positions while keeping endpoints
        val cleaned = mutableListOf(sorted.first())
        for (i in 1 until sorted.lastIndex) {
            val prev = cleaned.last()
            val cur = sorted[i]
            if (cur.pos - prev.pos >= 0.02 && 1.0 - cur.pos >= 0.02) {
                cleaned += cur
            }
        }
        cleaned += sorted.last()
        return cleaned
    }

    private fun segUnitTime(du: Double, v0: Double, v1: Double): Double {
        if (du <= 1e-9) return 0.0
        val dv = v1 - v0
        return if (abs(dv) < 1e-4) {
            du / v0
        } else {
            du * (ln(v1 / v0) / dv)
        }
    }

    /** Total timeline duration per 1 tick of source media when traversed by [curve]. */
    fun unitTimeIntegral(curve: List<SpeedCurvePoint>): Double {
        if (curve.size < 2) return 1.0
        val pts = normalize(curve)
        var total = 0.0
        for (i in 0 until pts.lastIndex) {
            total += segUnitTime(pts[i + 1].pos - pts[i].pos, pts[i].speed, pts[i + 1].speed)
        }
        return total.coerceAtLeast(1.0 / MAX_SPEED)
    }

    fun sourceSpanTicksForClip(clipDurationTicks: Long, uniformSpeed: Double, curve: List<SpeedCurvePoint>): Long {
        if (clipDurationTicks <= 0L) return 0L
        if (curve.size < 2) {
            return (clipDurationTicks * abs(uniformSpeed).coerceIn(MIN_SPEED, 10.0)).roundToLong()
        }
        return (clipDurationTicks.toDouble() / unitTimeIntegral(curve)).roundToLong().coerceAtLeast(1L)
    }

    fun durationTicksForSourceSpan(sourceSpanTicks: Long, uniformSpeed: Double, curve: List<SpeedCurvePoint>): Long {
        if (sourceSpanTicks <= 0L) return 0L
        if (curve.size < 2) {
            return (sourceSpanTicks.toDouble() / abs(uniformSpeed).coerceIn(MIN_SPEED, 10.0)).roundToLong().coerceAtLeast(1L)
        }
        return (sourceSpanTicks.toDouble() * unitTimeIntegral(curve)).roundToLong().coerceAtLeast(1L)
    }

    /**
     * Given [relTimelineTicks] in `0..clipDurationTicks`, returns the normalized source fraction `u` in `0.0..1.0`.
     */
    fun sourceProgressAtTimelineTick(
        relTimelineTicks: Long,
        clipDurationTicks: Long,
        curve: List<SpeedCurvePoint>,
    ): Double {
        if (clipDurationTicks <= 0L) return 0.0
        val tNorm = (relTimelineTicks.toDouble() / clipDurationTicks.toDouble()).coerceIn(0.0, 1.0)
        if (curve.size < 2) return tNorm
        val pts = normalize(curve)
        val totalUnit = unitTimeIntegral(pts)
        val targetUnitTime = tNorm * totalUnit

        var accTime = 0.0
        for (i in 0 until pts.lastIndex) {
            val u0 = pts[i].pos
            val u1 = pts[i + 1].pos
            val du = u1 - u0
            val v0 = pts[i].speed
            val v1 = pts[i + 1].speed
            val segT = segUnitTime(du, v0, v1)
            if (targetUnitTime <= accTime + segT || i == pts.lastIndex - 1) {
                val localT = (targetUnitTime - accTime).coerceIn(0.0, segT)
                val dv = v1 - v0
                val w = if (abs(dv) < 1e-4 || du <= 1e-9) {
                    if (segT <= 1e-9) 0.0 else (localT / segT)
                } else {
                    val ratio = exp(localT * dv / du)
                    ((v0 * ratio - v0) / dv).coerceIn(0.0, 1.0)
                }
                return (u0 + du * w).coerceIn(0.0, 1.0)
            }
            accTime += segT
        }
        return 1.0
    }

    fun sourceOffsetTicks(
        relTimelineTicks: Long,
        clipDurationTicks: Long,
        uniformSpeed: Double,
        curve: List<SpeedCurvePoint>,
    ): Long {
        if (clipDurationTicks <= 0L || relTimelineTicks <= 0L) return 0L
        if (curve.size < 2) {
            return (relTimelineTicks * abs(uniformSpeed).coerceIn(MIN_SPEED, 10.0)).roundToLong()
        }
        val sourceSpan = sourceSpanTicksForClip(clipDurationTicks, uniformSpeed, curve)
        val u = sourceProgressAtTimelineTick(relTimelineTicks, clipDurationTicks, curve)
        return (u * sourceSpan.toDouble()).roundToLong()
    }

    fun effectiveSpeedAt(
        relTimelineTicks: Long,
        clipDurationTicks: Long,
        uniformSpeed: Double,
        curve: List<SpeedCurvePoint>,
    ): Double {
        if (curve.size < 2) return abs(uniformSpeed).coerceIn(MIN_SPEED, 10.0)
        val pts = normalize(curve)
        val u = sourceProgressAtTimelineTick(relTimelineTicks, clipDurationTicks, pts)
        return speedAtSourceProgress(u, pts)
    }

    fun speedAtSourceProgress(u: Double, curve: List<SpeedCurvePoint>): Double {
        if (curve.size < 2) return 1.0
        val pts = normalize(curve)
        val clamped = u.coerceIn(0.0, 1.0)
        for (i in 0 until pts.lastIndex) {
            val a = pts[i]
            val b = pts[i + 1]
            if (clamped <= b.pos || i == pts.lastIndex - 1) {
                val span = (b.pos - a.pos).coerceAtLeast(1e-6)
                val f = ((clamped - a.pos) / span).coerceIn(0.0, 1.0)
                return (a.speed + (b.speed - a.speed) * f).coerceIn(MIN_SPEED, MAX_SPEED)
            }
        }
        return pts.last().speed
    }

    fun timelineProgressAtSourceProgress(u: Double, curve: List<SpeedCurvePoint>): Double {
        if (curve.size < 2) return u.coerceIn(0.0, 1.0)
        val pts = normalize(curve)
        val total = unitTimeIntegral(pts)
        val targetU = u.coerceIn(0.0, 1.0)
        var acc = 0.0
        for (i in 0 until pts.lastIndex) {
            val u0 = pts[i].pos
            val u1 = pts[i + 1].pos
            val v0 = pts[i].speed
            val v1 = pts[i + 1].speed
            if (targetU >= u1) {
                acc += segUnitTime(u1 - u0, v0, v1)
            } else {
                val partDu = (targetU - u0).coerceAtLeast(0.0)
                val frac = if (u1 - u0 <= 1e-9) 0.0 else partDu / (u1 - u0)
                val vMid = v0 + (v1 - v0) * frac
                acc += segUnitTime(partDu, v0, vMid)
                break
            }
        }
        return (acc / total).coerceIn(0.0, 1.0)
    }

    fun splitCurveAtTimelineTick(
        relTimelineTicks: Long,
        clipDurationTicks: Long,
        curve: List<SpeedCurvePoint>,
    ): Pair<List<SpeedCurvePoint>, List<SpeedCurvePoint>> {
        if (curve.size < 2) return emptyList<SpeedCurvePoint>() to emptyList()
        val pts = normalize(curve)
        val uCut = sourceProgressAtTimelineTick(relTimelineTicks, clipDurationTicks, pts).coerceIn(0.02, 0.98)
        val vCut = speedAtSourceProgress(uCut, pts)

        val leftRaw = mutableListOf<SpeedCurvePoint>()
        for (p in pts) {
            if (p.pos < uCut - 1e-4) {
                leftRaw += SpeedCurvePoint((p.pos / uCut).coerceIn(0.0, 1.0), p.speed)
            }
        }
        leftRaw += SpeedCurvePoint(1.0, vCut)

        val rightSpan = (1.0 - uCut).coerceAtLeast(1e-4)
        val rightRaw = mutableListOf(SpeedCurvePoint(0.0, vCut))
        for (p in pts) {
            if (p.pos > uCut + 1e-4) {
                rightRaw += SpeedCurvePoint(((p.pos - uCut) / rightSpan).coerceIn(0.0, 1.0), p.speed)
            }
        }
        return normalize(leftRaw) to normalize(rightRaw)
    }
}
