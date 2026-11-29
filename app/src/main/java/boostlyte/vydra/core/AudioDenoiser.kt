package boostlyte.vydra.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Lightweight streaming-safe audio noise suppressor:
 * 1) 85 Hz 1-pole high-pass filter removes rumble/DC offset.
 * 2) Adaptive noise-floor soft downward expander attenuates steady background hiss/hum
 *    proportional to [amount] in 0.0..1.0 without abrupt gating clicks.
 * 3) Gentle high-frequency hiss damping during low-level segments.
 */
object AudioDenoiser {
    const val WARMUP_FRAMES = 512

    fun processInPlace(
        interleavedStereo: FloatArray,
        frames: Int,
        sampleRate: Int,
        amount: Double,
    ) {
        val amt = amount.coerceIn(0.0, 1.0).toFloat()
        if (amt <= 0.005f || frames <= 0 || interleavedStereo.size < frames * 2) return

        val rate = sampleRate.coerceIn(8000, 192_000).toFloat()
        // 85 Hz high-pass RC coefficient
        val rcHp = 1.0f / (2.0f * PI.toFloat() * 85f)
        val dt = 1.0f / rate
        val hpAlpha = rcHp / (rcHp + dt)

        // Envelope follower coefficients
        val attackCoeff = exp(-1.0f / (0.004f * rate))
        val releaseCoeff = exp(-1.0f / (0.085f * rate))
        val gainSmoothCoeff = exp(-1.0f / (0.012f * rate))

        // Gentle HF rolloff when gate is active
        val rcLp = 1.0f / (2.0f * PI.toFloat() * 6800f)
        val lpAlpha = dt / (rcLp + dt)

        var prevInL = 0f
        var prevInR = 0f
        var prevHpL = 0f
        var prevHpR = 0f
        var lpL = 0f
        var lpR = 0f
        var env = 0f
        var noiseFloor = 0.006f
        var gain = 1f

        val baseThresh = 0.004f + amt * 0.032f
        val minGain = (1.0f - amt * 0.90f).coerceIn(0.06f, 1.0f)

        for (i in 0 until frames) {
            val li = i * 2
            val ri = li + 1
            val inL = interleavedStereo[li]
            val inR = interleavedStereo[ri]

            // High-pass stage
            val hpL = hpAlpha * (prevHpL + inL - prevInL)
            val hpR = hpAlpha * (prevHpR + inR - prevInR)
            prevInL = inL
            prevInR = inR
            prevHpL = hpL
            prevHpR = hpR

            // Envelope tracking
            val peak = max(abs(hpL), abs(hpR))
            env = if (peak > env) {
                attackCoeff * env + (1f - attackCoeff) * peak
            } else {
                releaseCoeff * env + (1f - releaseCoeff) * peak
            }

            // Track noise floor slowly during low-amplitude frames
            if (env < noiseFloor * 2.2f || i < WARMUP_FRAMES) {
                val trackRate = if (i < WARMUP_FRAMES) 0.02f else 0.0015f
                noiseFloor = (noiseFloor * (1f - trackRate) + env * trackRate).coerceIn(0.0015f, 0.08f)
            }

            val threshold = max(baseThresh, noiseFloor * (1.25f + amt * 1.6f)).coerceAtMost(0.18f)
            val targetGain = if (env >= threshold) {
                1.0f
            } else {
                val ratio = (env / threshold.coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
                val curve = ratio.pow(1.4f + amt * 0.8f)
                (minGain + (1f - minGain) * curve).coerceIn(minGain, 1f)
            }
            gain = gainSmoothCoeff * gain + (1f - gainSmoothCoeff) * targetGain

            // Apply gentle hiss softening proportional to attenuation
            lpL += lpAlpha * (hpL - lpL)
            lpR += lpAlpha * (hpR - lpR)
            val hissBlend = ((1f - gain) * amt * 0.55f).coerceIn(0f, 0.55f)
            val outL = (hpL * (1f - hissBlend) + lpL * hissBlend) * gain
            val outR = (hpR * (1f - hissBlend) + lpR * hissBlend) * gain

            interleavedStereo[li] = outL.coerceIn(-1.5f, 1.5f)
            interleavedStereo[ri] = outR.coerceIn(-1.5f, 1.5f)
        }
    }
}
