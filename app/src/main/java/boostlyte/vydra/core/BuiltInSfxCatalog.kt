package boostlyte.vydra.core

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

data class SfxDef(
    val id: String,
    val name: String,
    val category: String,
    val durationMs: Int,
)

/**
 * Pure-Kotlin 48 kHz stereo 16-bit PCM WAV procedural SFX synthesizer.
 * Zero APK binary bloat — generates deterministic, studio-clean sound effects on demand.
 */
object BuiltInSfxCatalog {
    const val SAMPLE_RATE = 48_000

    val CATEGORIES: List<String> = listOf("All", "Transitions", "Pop & UI", "Accents")

    val ALL: List<SfxDef> = listOf(
        // Transitions
        SfxDef("whoosh", "Whoosh", "Transitions", 550),
        SfxDef("swipe", "Swipe", "Transitions", 340),
        SfxDef("glitch", "Glitch", "Transitions", 420),
        SfxDef("impact_boom", "Impact boom", "Transitions", 900),
        SfxDef("riser", "Riser", "Transitions", 1100),
        // Pop & UI
        SfxDef("pop", "Pop", "Pop & UI", 160),
        SfxDef("bubble", "Bubble", "Pop & UI", 220),
        SfxDef("click", "Click", "Pop & UI", 90),
        SfxDef("snap", "Snap", "Pop & UI", 180),
        SfxDef("ping", "Ping", "Pop & UI", 520),
        // Accents
        SfxDef("chime", "Chime", "Accents", 850),
        SfxDef("success", "Success", "Accents", 760),
        SfxDef("shutter", "Shutter", "Accents", 240),
        SfxDef("buzz", "Alert", "Accents", 440),
        SfxDef("zap", "Zap", "Accents", 320),
    )

    fun find(id: String): SfxDef? = ALL.firstOrNull { it.id == id }

    fun ensureSfxWav(sfxId: String, targetDir: File): File {
        val def = find(sfxId) ?: ALL.first()
        targetDir.mkdirs()
        val outFile = File(targetDir, "sfx_${def.id}.wav")
        if (outFile.isFile && outFile.length() > 44L) return outFile

        val frames = ((def.durationMs / 1000.0) * SAMPLE_RATE).roundToInt().coerceAtLeast(480)
        val stereo = synthesizeStereo(def.id, frames, SAMPLE_RATE)
        writeStereoPcm16Wav(outFile, stereo, SAMPLE_RATE)
        return outFile
    }

    internal fun synthesizeStereo(sfxId: String, frames: Int, rate: Int): FloatArray {
        val out = FloatArray(frames * 2)
        var rng = (sfxId.hashCode().toLong() and 0x7FFF_FFFFL) or 1L
        fun nextNoise(): Float {
            rng = (rng * 6364136223846793005L + 1442695040888963407L)
            val v = ((rng ushr 33) and 0x7FFFFFFFL).toFloat() / 0x3FFFFFFFL.toFloat() - 1f
            return v.coerceIn(-1f, 1f)
        }

        var lpStateL = 0f
        var lpStateR = 0f
        var phaseA = 0.0
        var phaseB = 0.0
        var phaseC = 0.0

        for (i in 0 until frames) {
            val t = i.toDouble() / rate.toDouble()
            val p = i.toDouble() / frames.coerceAtLeast(1).toDouble()
            val (l, r) = when (sfxId) {
                "whoosh" -> {
                    val env = sin(PI * p).pow(1.4).toFloat()
                    val cutoff = (0.04f + 0.38f * sin(PI * p).toFloat())
                    val nL = nextNoise()
                    val nR = nextNoise()
                    lpStateL += (nL - lpStateL) * cutoff
                    lpStateR += (nR - lpStateR) * cutoff
                    (lpStateL * env * 0.85f) to (lpStateR * env * 0.85f)
                }
                "swipe" -> {
                    val env = (1.0 - p).pow(1.8).toFloat() * minOf(1f, (i / (rate * 0.01f)))
                    val freq = 140.0 + 1800.0 * (1.0 - p).pow(2.0)
                    phaseA += 2.0 * PI * freq / rate
                    val n = nextNoise() * 0.35f
                    lpStateL += (n - lpStateL) * 0.25f
                    val s = (sin(phaseA).toFloat() * 0.5f + lpStateL) * env * 0.78f
                    s to s
                }
                "glitch" -> {
                    val step = (p * 12.0).toInt()
                    val gate = if ((step % 3) != 1) 1f else 0.15f
                    val freq = 180.0 + ((step * 317) % 1400)
                    phaseA += 2.0 * PI * freq / rate
                    val sq = if (sin(phaseA) >= 0.0) 1f else -1f
                    val env = (1.0 - p).toFloat() * gate
                    val lOut = (sq * 0.4f + nextNoise() * 0.35f) * env
                    val rOut = (sq * 0.35f + nextNoise() * 0.45f) * env
                    lOut to rOut
                }
                "impact_boom" -> {
                    val env = exp(-t * 4.2).toFloat() * minOf(1f, (i / (rate * 0.004f)))
                    val subFreq = 125.0 * exp(-t * 6.5) + 38.0
                    phaseA += 2.0 * PI * subFreq / rate
                    val hitEnv = exp(-t * 28.0).toFloat()
                    val punch = sin(phaseA).toFloat() * env * 0.9f
                    val crack = nextNoise() * hitEnv * 0.45f
                    (punch + crack).coerceIn(-0.98f, 0.98f).let { it to it }
                }
                "riser" -> {
                    val env = p.pow(1.5).toFloat() * (1f - (p.pow(12.0)).toFloat())
                    val freq = 90.0 * (2.0).pow(p * 3.8)
                    phaseA += 2.0 * PI * freq / rate
                    phaseB += 2.0 * PI * (freq * 1.5) / rate
                    val n = nextNoise() * 0.2f
                    lpStateL += (n - lpStateL) * (0.05f + 0.45f * p.toFloat())
                    val s = ((sin(phaseA) * 0.55 + sin(phaseB) * 0.25).toFloat() + lpStateL) * env * 0.78f
                    s to s
                }
                "pop" -> {
                    val env = exp(-t * 34.0).toFloat() * minOf(1f, (i / (rate * 0.002f)))
                    val freq = 220.0 + 480.0 * exp(-t * 45.0)
                    phaseA += 2.0 * PI * freq / rate
                    val s = sin(phaseA).toFloat() * env * 0.85f
                    s to s
                }
                "bubble" -> {
                    val env = sin(PI * p).pow(0.8).toFloat() * exp(-t * 9.0).toFloat()
                    val freq = 320.0 + 680.0 * p.pow(1.4)
                    phaseA += 2.0 * PI * freq / rate
                    val s = sin(phaseA).toFloat() * env * 0.85f
                    s to s
                }
                "click" -> {
                    val env = exp(-t * 95.0).toFloat()
                    val freq = 1600.0
                    phaseA += 2.0 * PI * freq / rate
                    val s = (sin(phaseA).toFloat() * 0.65f + nextNoise() * 0.35f) * env * 0.85f
                    s to s
                }
                "snap" -> {
                    val env = exp(-t * 36.0).toFloat()
                    val bodyEnv = exp(-t * 55.0).toFloat()
                    phaseA += 2.0 * PI * 1950.0 / rate
                    val s = (nextNoise() * env * 0.55f + sin(phaseA).toFloat() * bodyEnv * 0.5f) * 0.9f
                    s to s
                }
                "ping" -> {
                    val env = exp(-t * 7.5).toFloat() * minOf(1f, (i / (rate * 0.002f)))
                    phaseA += 2.0 * PI * 1320.0 / rate
                    phaseB += 2.0 * PI * 2640.0 / rate
                    val s = (sin(phaseA) * 0.72 + sin(phaseB) * 0.18).toFloat() * env * 0.78f
                    s to s
                }
                "chime" -> {
                    val env = exp(-t * 4.5).toFloat() * minOf(1f, (i / (rate * 0.004f)))
                    phaseA += 2.0 * PI * 880.0 / rate
                    phaseB += 2.0 * PI * 1318.5 / rate
                    phaseC += 2.0 * PI * 1760.0 / rate
                    val s = (sin(phaseA) * 0.45 + sin(phaseB) * 0.35 + sin(phaseC) * 0.25).toFloat() * env * 0.72f
                    s to s
                }
                "success" -> {
                    val t2 = (t - 0.16).coerceAtLeast(0.0)
                    val env1 = exp(-t * 8.0).toFloat() * minOf(1f, (i / (rate * 0.003f)))
                    val env2 = if (t >= 0.16) exp(-t2 * 5.0).toFloat() * minOf(1f, ((t2 * rate).toFloat() / (rate * 0.003f))) else 0f
                    phaseA += 2.0 * PI * 523.25 / rate
                    phaseB += 2.0 * PI * 659.25 / rate
                    phaseC += 2.0 * PI * 1046.50 / rate
                    val n1 = (sin(phaseA) * 0.6 + sin(phaseB) * 0.35).toFloat() * env1
                    val n2 = (sin(phaseB) * 0.4 + sin(phaseC) * 0.6).toFloat() * env2
                    val s = (n1 + n2) * 0.68f
                    s to s
                }
                "shutter" -> {
                    val c1 = exp(-t * 95.0).toFloat()
                    val t2 = (t - 0.075).coerceAtLeast(0.0)
                    val c2 = if (t >= 0.075) exp(-t2 * 85.0).toFloat() else 0f
                    val env = c1 + c2 * 0.85f
                    val s = nextNoise() * env * 0.82f
                    s to s
                }
                "buzz" -> {
                    val env = sin(PI * p).pow(0.4).toFloat()
                    phaseA += 2.0 * PI * 210.0 / rate
                    phaseB += 2.0 * PI * 224.0 / rate
                    val s = (sin(phaseA) * 0.45 + sin(phaseB) * 0.45).toFloat() * env * 0.7f
                    s to s
                }
                "zap" -> {
                    val env = exp(-t * 11.0).toFloat() * minOf(1f, (i / (rate * 0.002f)))
                    val freq = 2200.0 * exp(-t * 10.5) + 120.0
                    phaseA += 2.0 * PI * freq / rate
                    val saw = ((phaseA / (2.0 * PI)) % 1.0) * 2.0 - 1.0
                    val s = (saw * 0.45 + sin(phaseA) * 0.55).toFloat() * env * 0.78f
                    s to s
                }
                else -> 0f to 0f
            }

            // Click-free edge fade (3 ms)
            val edgeFade = minOf(1f, i / (rate * 0.003f), (frames - 1 - i) / (rate * 0.003f)).coerceIn(0f, 1f)
            out[i * 2] = (l * edgeFade).coerceIn(-0.98f, 0.98f)
            out[i * 2 + 1] = (r * edgeFade).coerceIn(-0.98f, 0.98f)
        }
        return out
    }

    private fun writeStereoPcm16Wav(file: File, interleavedStereo: FloatArray, sampleRate: Int) {
        val totalSamples = interleavedStereo.size
        val dataBytes = totalSamples * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM fmt chunk size
            putShort(1) // PCM
            putShort(2) // stereo
            putInt(sampleRate)
            putInt(sampleRate * 4)
            putShort(4) // block align
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()

        val body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in interleavedStereo) {
            val pcm = (s.coerceIn(-1f, 1f) * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            body.putShort(pcm)
        }

        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(body.array())
        }
    }
}
