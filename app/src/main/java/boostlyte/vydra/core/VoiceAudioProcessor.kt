package boostlyte.vydra.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin stereo voice-changer & 3-band EQ processor.
 * Designed to run cleanly inside [Renderer.mix] with warmup frames so chunked playback and export
 * stay click-free and preserve clip duration.
 */
object VoiceAudioProcessor {
    const val WARMUP_FRAMES = 4096

    fun processInPlace(
        interleavedStereo: FloatArray,
        frames: Int,
        sampleRate: Int,
        settings: AudioEqSettings,
    ) {
        if (!settings.isActive || frames <= 0 || interleavedStereo.size < frames * 2) return
        val rate = sampleRate.coerceIn(8000, 192_000).toDouble()

        // 1. Voice-changer time/pitch/modulation pass before EQ
        when (settings.preset) {
            VoiceEffectPreset.VOICE_DEEP -> applyPitchShiftInPlace(interleavedStereo, frames, rate, semitones = -4.5)
            VoiceEffectPreset.VOICE_HIGH -> applyPitchShiftInPlace(interleavedStereo, frames, rate, semitones = 5.5)
            VoiceEffectPreset.VOICE_ROBOT -> applyRobotInPlace(interleavedStereo, frames, rate)
            VoiceEffectPreset.VOICE_ECHO -> applyEchoInPlace(interleavedStereo, frames, rate)
            else -> Unit
        }

        // 2. Preset tonal shaping + user 3-band EQ
        val (pBass, pMid, pTreble, hpHz, lpHz, drive) = presetToneFor(settings.preset)
        val totalBass = (pBass + settings.bassDb).coerceIn(-12.0, 12.0)
        val totalMid = (pMid + settings.midDb).coerceIn(-12.0, 12.0)
        val totalTreble = (pTreble + settings.trebleDb).coerceIn(-12.0, 12.0)

        val filters = mutableListOf<StereoBiquad>()
        if (hpHz > 20.0) filters += BiquadBuilder.highPass(rate, hpHz, q = 0.707)
        if (lpHz < rate * 0.45) filters += BiquadBuilder.lowPass(rate, lpHz, q = 0.707)
        if (abs(totalBass) >= 0.25) filters += BiquadBuilder.lowShelf(rate, 160.0, totalBass)
        if (abs(totalMid) >= 0.25) filters += BiquadBuilder.peaking(rate, 1150.0, q = 0.95, gainDb = totalMid)
        if (abs(totalTreble) >= 0.25) filters += BiquadBuilder.highShelf(rate, 5200.0, totalTreble)

        for (i in 0 until frames) {
            var l = interleavedStereo[i * 2]
            var r = interleavedStereo[i * 2 + 1]
            for (f in filters) {
                val (ol, or) = f.step(l, r)
                l = ol
                r = or
            }
            if (drive > 1.01f) {
                l = kotlin.math.tanh((l * drive).toDouble()).toFloat()
                r = kotlin.math.tanh((r * drive).toDouble()).toFloat()
            }
            interleavedStereo[i * 2] = l.coerceIn(-1.25f, 1.25f)
            interleavedStereo[i * 2 + 1] = r.coerceIn(-1.25f, 1.25f)
        }
    }

    private data class ToneProfile(
        val bassDb: Double,
        val midDb: Double,
        val trebleDb: Double,
        val hpHz: Double,
        val lpHz: Double,
        val drive: Float,
    )

    private fun presetToneFor(preset: VoiceEffectPreset): ToneProfile = when (preset) {
        VoiceEffectPreset.NONE -> ToneProfile(0.0, 0.0, 0.0, 0.0, 96_000.0, 1.0f)
        VoiceEffectPreset.EQ_VOCAL_CRISP -> ToneProfile(-2.0, 3.0, 5.5, 95.0, 96_000.0, 1.0f)
        VoiceEffectPreset.EQ_BASS_BOOST -> ToneProfile(7.5, -1.0, 1.0, 0.0, 96_000.0, 1.08f)
        VoiceEffectPreset.EQ_RADIO -> ToneProfile(-7.0, 5.0, -3.5, 280.0, 4200.0, 1.25f)
        VoiceEffectPreset.EQ_PHONE -> ToneProfile(-10.0, 6.0, -8.0, 450.0, 2900.0, 1.35f)
        VoiceEffectPreset.EQ_WARM -> ToneProfile(4.0, 1.5, -2.5, 55.0, 11_000.0, 1.05f)
        VoiceEffectPreset.VOICE_DEEP -> ToneProfile(3.5, 0.5, -1.0, 0.0, 96_000.0, 1.05f)
        VoiceEffectPreset.VOICE_HIGH -> ToneProfile(-2.5, 1.5, 2.5, 110.0, 96_000.0, 1.0f)
        VoiceEffectPreset.VOICE_ROBOT -> ToneProfile(-2.0, 4.0, 2.0, 160.0, 6500.0, 1.15f)
        VoiceEffectPreset.VOICE_ECHO -> ToneProfile(0.5, 1.0, 1.5, 0.0, 96_000.0, 1.0f)
        VoiceEffectPreset.VOICE_MEGAPHONE -> ToneProfile(-9.0, 8.0, -4.0, 520.0, 3400.0, 2.1f)
    }

    /**
     * Dual-tap Hann-windowed granular pitch shifter keeping playback speed / duration 1:1.
     */
    private fun applyPitchShiftInPlace(buf: FloatArray, frames: Int, rate: Double, semitones: Double) {
        val ratio = 2.0.pow(semitones / 12.0)
        val winSize = ((rate * 0.042).toInt()).coerceIn(512, 4096)
        val ringCap = winSize * 4
        val ringL = FloatArray(ringCap)
        val ringR = FloatArray(ringCap)
        var writePos = 0

        // Dual cross-faded read delay phases in [0..1)
        var phA = 0.0
        val phStep = (1.0 - ratio) / winSize.toDouble()

        fun readRing(arr: FloatArray, pos: Double): Float {
            var p = pos % ringCap
            if (p < 0) p += ringCap
            val i0 = p.toInt() % ringCap
            val i1 = (i0 + 1) % ringCap
            val frac = (p - p.toInt()).toFloat()
            return arr[i0] * (1f - frac) + arr[i1] * frac
        }

        for (i in 0 until frames) {
            ringL[writePos] = buf[i * 2]
            ringR[writePos] = buf[i * 2 + 1]

            phA = ((phA + phStep) % 1.0 + 1.0) % 1.0
            val phB = (phA + 0.5) % 1.0

            val delayA = phA * winSize + 4.0
            val delayB = phB * winSize + 4.0

            val wA = (0.5 * (1.0 - cos(2.0 * PI * phA))).toFloat()
            val wB = (0.5 * (1.0 - cos(2.0 * PI * phB))).toFloat()
            val norm = (wA + wB).coerceAtLeast(1e-4f)

            val rPosA = writePos.toDouble() - delayA
            val rPosB = writePos.toDouble() - delayB

            val l = (readRing(ringL, rPosA) * wA + readRing(ringL, rPosB) * wB) / norm
            val r = (readRing(ringR, rPosA) * wA + readRing(ringR, rPosB) * wB) / norm

            buf[i * 2] = l
            buf[i * 2 + 1] = r
            writePos = (writePos + 1) % ringCap
        }
    }

    private fun applyRobotInPlace(buf: FloatArray, frames: Int, rate: Double) {
        val combDelay = (rate * 0.0085).toInt().coerceIn(64, 1024)
        val delayL = FloatArray(combDelay)
        val delayR = FloatArray(combDelay)
        var dIdx = 0
        var modPhase = 0.0
        val modStep = 2.0 * PI * 115.0 / rate
        for (i in 0 until frames) {
            modPhase += modStep
            val carrier = 0.55f + 0.45f * sin(modPhase).toFloat()
            val inL = buf[i * 2]
            val inR = buf[i * 2 + 1]
            val combL = delayL[dIdx]
            val combR = delayR[dIdx]
            delayL[dIdx] = inL + combL * 0.48f
            delayR[dIdx] = inR + combR * 0.48f
            dIdx = (dIdx + 1) % combDelay
            buf[i * 2] = ((inL * carrier) * 0.72f + combL * 0.35f).coerceIn(-1.1f, 1.1f)
            buf[i * 2 + 1] = ((inR * carrier) * 0.72f + combR * 0.35f).coerceIn(-1.1f, 1.1f)
        }
    }

    private fun applyEchoInPlace(buf: FloatArray, frames: Int, rate: Double) {
        val d1 = (rate * 0.165).toInt().coerceIn(512, 32768)
        val d2 = (rate * 0.320).toInt().coerceIn(1024, 65536)
        val ringL = FloatArray(d2 + 1)
        val ringR = FloatArray(d2 + 1)
        var w = 0
        for (i in 0 until frames) {
            val inL = buf[i * 2]
            val inR = buf[i * 2 + 1]
            val idx1 = (w - d1 + ringL.size) % ringL.size
            val idx2 = (w - d2 + ringL.size) % ringL.size
            val echoL = ringL[idx1] * 0.38f + ringL[idx2] * 0.22f
            val echoR = ringR[idx1] * 0.38f + ringR[idx2] * 0.22f
            ringL[w] = inL + ringL[idx1] * 0.28f
            ringR[w] = inR + ringR[idx1] * 0.28f
            w = (w + 1) % ringL.size
            buf[i * 2] = (inL + echoL).coerceIn(-1.2f, 1.2f)
            buf[i * 2 + 1] = (inR + echoR).coerceIn(-1.2f, 1.2f)
        }
    }

    private class StereoBiquad(
        private val b0: Float,
        private val b1: Float,
        private val b2: Float,
        private val a1: Float,
        private val a2: Float,
    ) {
        private var z1L = 0f
        private var z2L = 0f
        private var z1R = 0f
        private var z2R = 0f

        fun step(inL: Float, inR: Float): Pair<Float, Float> {
            val outL = b0 * inL + z1L
            z1L = b1 * inL - a1 * outL + z2L
            z2L = b2 * inL - a2 * outL

            val outR = b0 * inR + z1R
            z1R = b1 * inR - a1 * outR + z2R
            z2R = b2 * inR - a2 * outR
            return outL to outR
        }
    }

    private object BiquadBuilder {
        fun lowPass(rate: Double, freq: Double, q: Double): StereoBiquad {
            val w0 = 2.0 * PI * (freq / rate).coerceIn(0.001, 0.49)
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            return StereoBiquad(
                ((1.0 - cosW0) * 0.5 / a0).toFloat(),
                ((1.0 - cosW0) / a0).toFloat(),
                ((1.0 - cosW0) * 0.5 / a0).toFloat(),
                (-2.0 * cosW0 / a0).toFloat(),
                ((1.0 - alpha) / a0).toFloat(),
            )
        }

        fun highPass(rate: Double, freq: Double, q: Double): StereoBiquad {
            val w0 = 2.0 * PI * (freq / rate).coerceIn(0.001, 0.49)
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            return StereoBiquad(
                ((1.0 + cosW0) * 0.5 / a0).toFloat(),
                (-(1.0 + cosW0) / a0).toFloat(),
                ((1.0 + cosW0) * 0.5 / a0).toFloat(),
                (-2.0 * cosW0 / a0).toFloat(),
                ((1.0 - alpha) / a0).toFloat(),
            )
        }

        fun peaking(rate: Double, freq: Double, q: Double, gainDb: Double): StereoBiquad {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * (freq / rate).coerceIn(0.001, 0.49)
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha / a
            return StereoBiquad(
                ((1.0 + alpha * a) / a0).toFloat(),
                ((-2.0 * cosW0) / a0).toFloat(),
                ((1.0 - alpha * a) / a0).toFloat(),
                ((-2.0 * cosW0) / a0).toFloat(),
                ((1.0 - alpha / a) / a0).toFloat(),
            )
        }

        fun lowShelf(rate: Double, freq: Double, gainDb: Double): StereoBiquad {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * (freq / rate).coerceIn(0.001, 0.49)
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / 2.0 * sqrt((a + 1.0 / a) * (1.0 / 0.9 - 1.0) + 2.0)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
            return StereoBiquad(
                (a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha) / a0).toFloat(),
                (2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0) / a0).toFloat(),
                (a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0).toFloat(),
                (-2.0 * ((a - 1.0) + (a + 1.0) * cosW0) / a0).toFloat(),
                (((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0).toFloat(),
            )
        }

        fun highShelf(rate: Double, freq: Double, gainDb: Double): StereoBiquad {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * (freq / rate).coerceIn(0.001, 0.49)
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / 2.0 * sqrt((a + 1.0 / a) * (1.0 / 0.9 - 1.0) + 2.0)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
            return StereoBiquad(
                (a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha) / a0).toFloat(),
                (-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0) / a0).toFloat(),
                (a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0).toFloat(),
                (2.0 * ((a - 1.0) - (a + 1.0) * cosW0) / a0).toFloat(),
                (((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0).toFloat(),
            )
        }
    }
}
