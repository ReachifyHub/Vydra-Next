package boostlyte.vydra.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Base64
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal data class WhisperSegment(
    val startSec: Double,
    val endSec: Double,
    val text: String,
)

/**
 * Pure-Kotlin OpenAI Whisper feature extractor (16 kHz mono -> [1, nMels, 3000] log-mel spectrogram).
 * Matches `whisper.audio.log_mel_spectrogram` (n_fft=400, hop_length=160, Slaney mel scale).
 */
internal object WhisperFeatureExtractor {
    const val SAMPLE_RATE = 16_000
    const val N_FFT = 400
    const val HOP_LENGTH = 160
    const val N_FRAMES = 3000
    const val CHUNK_SAMPLES = N_FRAMES * HOP_LENGTH // 480,000 samples = 30s
    private const val N_FREQS = N_FFT / 2 + 1       // 201 bins

    private val hannWindow: FloatArray by lazy {
        FloatArray(N_FFT) { n ->
            (0.5 * (1.0 - cos(2.0 * PI * n / N_FFT))).toFloat()
        }
    }

    // Cosine and sine tables [N_FREQS * N_FFT] for exact 400-point DFT matching whisper/torch.stft
    private val dftCos: FloatArray by lazy {
        FloatArray(N_FREQS * N_FFT).also { arr ->
            for (k in 0 until N_FREQS) {
                val base = k * N_FFT
                val angleStep = 2.0 * PI * k / N_FFT
                for (n in 0 until N_FFT) {
                    arr[base + n] = cos(angleStep * n).toFloat()
                }
            }
        }
    }

    private val dftSin: FloatArray by lazy {
        FloatArray(N_FREQS * N_FFT).also { arr ->
            for (k in 0 until N_FREQS) {
                val base = k * N_FFT
                val angleStep = 2.0 * PI * k / N_FFT
                for (n in 0 until N_FFT) {
                    arr[base + n] = sin(angleStep * n).toFloat()
                }
            }
        }
    }

    private val melFilters80: FloatArray by lazy { buildSlaneyMelFilters(80) }
    private val melFilters128: FloatArray by lazy { buildSlaneyMelFilters(128) }

    fun filtersFor(nMels: Int): FloatArray =
        if (nMels == 128) melFilters128 else buildSlaneyMelFiltersOrCached(nMels)

    private fun buildSlaneyMelFiltersOrCached(nMels: Int): FloatArray =
        if (nMels == 80) melFilters80 else buildSlaneyMelFilters(nMels)

    /**
     * Converts interleaved stereo float32 PCM at [srcRate] to mono 16 kHz float PCM.
     */
    fun stereoToMono16k(stereo: FloatArray, stereoFrames: Int, srcRate: Int): FloatArray {
        if (stereoFrames <= 0) return FloatArray(0)
        val monoSrc = FloatArray(stereoFrames) { i ->
            val l = stereo[i * 2]
            val r = stereo[i * 2 + 1]
            0.5f * (l + r)
        }
        if (srcRate == SAMPLE_RATE) return monoSrc
        val ratio = srcRate.toDouble() / SAMPLE_RATE.toDouble()
        val dstCount = max(1, (stereoFrames / ratio).toInt())
        return FloatArray(dstCount) { i ->
            val pos = i * ratio
            val idx = pos.toInt().coerceIn(0, stereoFrames - 1)
            val next = (idx + 1).coerceAtMost(stereoFrames - 1)
            val frac = (pos - idx).toFloat()
            monoSrc[idx] * (1f - frac) + monoSrc[next] * frac
        }
    }

    /**
     * Computes `[1, nMels, N_FRAMES]` log-mel spectrogram padded to 30 seconds.
     */
    fun computeLogMel(mono16k: FloatArray, nMels: Int = 80): FloatArray {
        val padded = FloatArray(CHUNK_SAMPLES)
        val copyLen = min(mono16k.size, CHUNK_SAMPLES)
        System.arraycopy(mono16k, 0, padded, 0, copyLen)

        val padHalf = N_FFT / 2 // 200
        // Reflect-padded buffer matching torch.stft(..., center=True, pad_mode="reflect")
        val stftInput = FloatArray(CHUNK_SAMPLES + 2 * padHalf)
        for (i in 0 until padHalf) {
            stftInput[padHalf - 1 - i] = padded[min(i + 1, CHUNK_SAMPLES - 1)]
        }
        System.arraycopy(padded, 0, stftInput, padHalf, CHUNK_SAMPLES)
        for (i in 0 until padHalf) {
            stftInput[padHalf + CHUNK_SAMPLES + i] = padded[max(0, CHUNK_SAMPLES - 2 - i)]
        }

        val filters = filtersFor(nMels)
        val win = hannWindow
        val cosTbl = dftCos
        val sinTbl = dftSin
        val out = FloatArray(nMels * N_FRAMES)
        val windowed = FloatArray(N_FFT)
        val magSq = FloatArray(N_FREQS)

        // Frames strictly beyond the non-zero audio region are pure zeros -> log10(1e-10) = -10f
        val activeFrames = min(N_FRAMES, (copyLen + padHalf + HOP_LENGTH - 1) / HOP_LENGTH + 1)

        var maxLogSpec = -10.0f
        for (t in 0 until N_FRAMES) {
            if (t >= activeFrames) {
                for (m in 0 until nMels) {
                    out[m * N_FRAMES + t] = -10.0f
                }
                continue
            }
            val start = t * HOP_LENGTH
            var nonZero = false
            for (n in 0 until N_FFT) {
                val v = stftInput[start + n] * win[n]
                windowed[n] = v
                if (v != 0f) nonZero = true
            }
            if (!nonZero) {
                for (m in 0 until nMels) {
                    out[m * N_FRAMES + t] = -10.0f
                }
                continue
            }
            for (k in 0 until N_FREQS) {
                val base = k * N_FFT
                var re = 0f
                var im = 0f
                var n = 0
                while (n < N_FFT) {
                    val w0 = windowed[n]
                    val w1 = windowed[n + 1]
                    val w2 = windowed[n + 2]
                    val w3 = windowed[n + 3]
                    re += w0 * cosTbl[base + n] + w1 * cosTbl[base + n + 1] +
                        w2 * cosTbl[base + n + 2] + w3 * cosTbl[base + n + 3]
                    im -= w0 * sinTbl[base + n] + w1 * sinTbl[base + n + 1] +
                        w2 * sinTbl[base + n + 2] + w3 * sinTbl[base + n + 3]
                    n += 4
                }
                magSq[k] = re * re + im * im
            }
            for (m in 0 until nMels) {
                val fBase = m * N_FREQS
                var melEnergy = 0f
                for (k in 0 until N_FREQS) {
                    melEnergy += filters[fBase + k] * magSq[k]
                }
                val logVal = log10(max(melEnergy, 1e-10f))
                out[m * N_FRAMES + t] = logVal
                if (logVal > maxLogSpec) maxLogSpec = logVal
            }
        }

        val floorClamp = maxLogSpec - 8.0f
        for (i in out.indices) {
            val clamped = max(out[i], floorClamp)
            out[i] = (clamped + 4.0f) * 0.25f
        }
        return out
    }

    /**
     * Exact librosa Slaney mel filterbank (`htk=False`, `norm='slaney'`, `sr=16000`, `n_fft=400`).
     */
    internal fun buildSlaneyMelFilters(nMels: Int): FloatArray {
        val fMin = 0.0
        val fMax = SAMPLE_RATE / 2.0
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = (minLogHz - fMin) / fSp // 15.0
        val logStep = ln(6.4) / 27.0

        fun hzToMel(hz: Double): Double =
            if (hz >= minLogHz) minLogMel + ln(hz / minLogHz) / logStep else (hz - fMin) / fSp

        fun melToHz(mel: Double): Double =
            if (mel >= minLogMel) minLogHz * exp(logStep * (mel - minLogMel)) else fMin + fSp * mel

        val melMin = hzToMel(fMin)
        val melMax = hzToMel(fMax)
        val nPoints = nMels + 2
        val melHz = DoubleArray(nPoints) { i ->
            val m = melMin + (melMax - melMin) * i / (nPoints - 1)
            melToHz(m)
        }
        val fftFreqs = DoubleArray(N_FREQS) { k ->
            k * (SAMPLE_RATE.toDouble() / N_FFT)
        }

        val weights = FloatArray(nMels * N_FREQS)
        for (m in 0 until nMels) {
            val lowerF = melHz[m]
            val centerF = melHz[m + 1]
            val upperF = melHz[m + 2]
            val denomLow = centerF - lowerF
            val denomHigh = upperF - centerF
            val enorm = 2.0 / max(upperF - lowerF, 1e-12)
            for (k in 0 until N_FREQS) {
                val f = fftFreqs[k]
                val lowSlope = if (denomLow > 0.0) (f - lowerF) / denomLow else 0.0
                val highSlope = if (denomHigh > 0.0) (upperF - f) / denomHigh else 0.0
                val w = max(0.0, min(lowSlope, highSlope)) * enorm
                weights[m * N_FREQS + k] = w.toFloat()
            }
        }
        return weights
    }
}

/**
 * Loads `sherpa-onnx` Whisper base64 `tokens.txt` and decodes UTF-8 subword byte sequences.
 */
internal class WhisperVocab(
    private val tokenBytes: Array<ByteArray?>,
) {
    fun decodeBytes(tokenIds: List<Int>): String {
        val baos = ByteArrayOutputStream()
        for (id in tokenIds) {
            if (id < 0 || id >= tokenBytes.size) continue
            val bytes = tokenBytes[id] ?: continue
            baos.write(bytes)
        }
        return String(baos.toByteArray(), Charsets.UTF_8)
    }

    companion object {
        fun load(file: File): WhisperVocab {
            val entries = ArrayList<Pair<Int, ByteArray>>(52_000)
            var maxId = 0
            val decoder = Base64.getDecoder()
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (rawLine in lines) {
                    val line = rawLine.trimEnd('\r', '\n')
                    if (line.isBlank()) continue
                    val sep = line.lastIndexOf(' ')
                    if (sep <= 0 || sep >= line.length - 1) continue
                    val b64 = line.substring(0, sep).trim()
                    val id = line.substring(sep + 1).trim().toIntOrNull() ?: continue
                    val bytes = runCatching { decoder.decode(b64) }.getOrNull() ?: continue
                    entries += id to bytes
                    if (id > maxId) maxId = id
                }
            }
            val table = arrayOfNulls<ByteArray>(maxId + 1)
            for ((id, bytes) in entries) {
                table[id] = bytes
            }
            return WhisperVocab(table)
        }
    }
}

/**
 * Parses `<|0.00|>` timestamp tokens and extracts `(startSec, endSec, text)` segments
 * from a Whisper decoded token stream.
 */
internal object WhisperTimestampParser {
    private val NOISE_ONLY = Regex("^\\s*(?:\\[[^\\]]*]|\\([^)]*\\)|♪+|\\.\\.\\.)\\s*$")

    fun parseSegments(
        tokens: List<Int>,
        timestampBegin: Int,
        eot: Int,
        vocab: WhisperVocab,
        maxWindowSec: Double,
    ): List<WhisperSegment> {
        val segments = mutableListOf<WhisperSegment>()
        var curStartSec: Double? = null
        val curTextTokens = mutableListOf<Int>()

        fun flush(endSec: Double) {
            val s = curStartSec ?: 0.0
            val e = max(s + 0.15, min(maxWindowSec, endSec))
            if (curTextTokens.isNotEmpty()) {
                val raw = vocab.decodeBytes(curTextTokens).trim()
                val cleaned = cleanCaptionText(raw)
                if (cleaned.isNotEmpty()) {
                    segments += WhisperSegment(s.coerceIn(0.0, maxWindowSec), e.coerceIn(0.0, maxWindowSec), cleaned)
                }
                curTextTokens.clear()
            }
            curStartSec = null
        }

        for (tok in tokens) {
            if (tok == eot) break
            if (tok >= timestampBegin) {
                val ts = (tok - timestampBegin) * 0.02
                if (curStartSec == null) {
                    curStartSec = ts
                } else if (curTextTokens.isEmpty()) {
                    curStartSec = ts
                } else {
                    flush(ts)
                }
            } else if (tok < 50257) {
                if (curStartSec == null) curStartSec = 0.0
                curTextTokens += tok
            }
        }

        if (curTextTokens.isNotEmpty()) {
            flush(maxWindowSec)
        }
        return segments
    }

    fun cleanCaptionText(raw: String): String {
        val collapsed = raw.replace(Regex("\\s+"), " ").trim()
        if (collapsed.isEmpty()) return ""
        if (NOISE_ONLY.matches(collapsed)) return ""
        return collapsed
    }
}

/**
 * ONNX Runtime Whisper engine running downloaded INT8 encoder/decoder models (`sherpa-onnx-whisper-*`).
 * Loads sessions directly from file paths to minimize Java heap usage on low-RAM Android devices.
 */
internal class WhisperEngine private constructor(
    private val env: OrtEnvironment,
    private val encoder: OrtSession,
    private val decoder: OrtSession,
    private val vocab: WhisperVocab,
    private val config: Config,
) : AutoCloseable {

    data class Config(
        val nMels: Int,
        val nAudioCtx: Int,
        val nTextLayer: Int,
        val nTextCtx: Int,
        val nTextState: Int,
        val sot: Int,
        val eot: Int,
        val translate: Int,
        val transcribe: Int,
        val noTimestamps: Int,
        val noSpeech: Int,
        val isMultilingual: Boolean,
        val langToId: Map<String, Int>,
        val sotSequence: List<Int>,
    ) {
        val timestampBegin: Int get() = noTimestamps + 1
    }

    private val melInputName = encoder.inputNames.firstOrNull() ?: "mel"
    private val encOutputNames = encoder.outputNames.toList()
    private val encCrossKName = encOutputNames.firstOrNull { it.contains("cross_k") } ?: encOutputNames.getOrNull(0)
    private val encCrossVName = encOutputNames.firstOrNull { it.contains("cross_v") } ?: encOutputNames.getOrNull(1)

    private val decInputNames = decoder.inputNames.toSet()
    private val decOutputNames = decoder.outputNames.toList()
    private val selfKName = if ("in_n_layer_self_k_cache" in decInputNames) "in_n_layer_self_k_cache" else "n_layer_self_k_cache"
    private val selfVName = if ("in_n_layer_self_v_cache" in decInputNames) "in_n_layer_self_v_cache" else "n_layer_self_v_cache"
    private val crossKName = if ("n_layer_cross_k" in decInputNames) "n_layer_cross_k" else "cross_k"
    private val crossVName = if ("n_layer_cross_v" in decInputNames) "n_layer_cross_v" else "cross_v"
    private val tokensName = if ("tokens" in decInputNames) "tokens" else "input_ids"
    private val offsetName = if ("offset" in decInputNames) "offset" else "offset"

    private val decLogitsName = decOutputNames.firstOrNull { it.contains("logit") } ?: decOutputNames.getOrNull(0)
    private val decOutKName = decOutputNames.firstOrNull { it.contains("self_k") || it.endsWith("_k_cache") } ?: decOutputNames.getOrNull(1)
    private val decOutVName = decOutputNames.firstOrNull { it.contains("self_v") || it.endsWith("_v_cache") } ?: decOutputNames.getOrNull(2)

    fun transcribeWindow(
        mono16k: FloatArray,
        language: String,
        isCancelled: () -> Boolean,
    ): List<WhisperSegment> {
        if (mono16k.isEmpty() || isCancelled()) return emptyList()
        val durationSec = min(30.0, mono16k.size.toDouble() / WhisperFeatureExtractor.SAMPLE_RATE)
        val mel = WhisperFeatureExtractor.computeLogMel(mono16k, config.nMels)
        val melShape = longArrayOf(1L, config.nMels.toLong(), WhisperFeatureExtractor.N_FRAMES.toLong())
        val melBuf = directFloatBuffer(mel)

        val encoderResult = OnnxTensor.createTensor(env, melBuf, melShape).use { melTensor ->
            encoder.run(mapOf(melInputName to melTensor))
        }

        return encoderResult.use { encOut ->
            if (isCancelled()) return@use emptyList()
            val crossK = resolveTensor(encOut, encCrossKName, 0)
            val crossV = resolveTensor(encOut, encCrossVName, 1)

            val cacheCount = config.nTextLayer * 1 * config.nTextCtx * config.nTextState
            val cacheShape = longArrayOf(
                config.nTextLayer.toLong(),
                1L,
                config.nTextCtx.toLong(),
                config.nTextState.toLong(),
            )
            val selfKBuf = directZeroFloatBuffer(cacheCount)
            val selfVBuf = directZeroFloatBuffer(cacheCount)

            // Feed prompt tokens strictly ONE token per step so mask [1, 1] always broadcasts cleanly
            // across cache length (offset + 1) inside ONNX attention nodes (avoids /Add_8 2-by-3 mismatch).
            var offset = 0L
            val sotLogits = runSingleTokenStep(
                token = config.sot.toLong(),
                offset = offset,
                selfKBuf = selfKBuf,
                selfVBuf = selfVBuf,
                cacheShape = cacheShape,
                crossK = crossK,
                crossV = crossV,
            )
            offset++

            if (isCancelled()) return@use emptyList()

            val remainingPrompt = buildRemainingPromptTokens(config, language, sotLogits)
            var currentLogits = sotLogits
            for (promptTok in remainingPrompt) {
                if (isCancelled()) return@use emptyList()
                currentLogits = runSingleTokenStep(
                    token = promptTok.toLong(),
                    offset = offset,
                    selfKBuf = selfKBuf,
                    selfVBuf = selfVBuf,
                    cacheShape = cacheShape,
                    crossK = crossK,
                    crossV = crossV,
                )
                offset++
            }

            if (isCancelled()) return@use emptyList()

            val generated = mutableListOf<Int>()
            val maxDecodeSteps = min(384, config.nTextCtx - 16)
            var lastTimestampTok = config.timestampBegin - 1
            var isFirstGenerated = true
            var lowEnergySilence = false
            val windowRms = kotlin.math.sqrt(
                mono16k.fold(0.0) { acc, v -> acc + v * v } / mono16k.size.coerceAtLeast(1)
            ).toFloat()

            for (step in 0 until maxDecodeSteps) {
                if (isCancelled()) return@use emptyList()

                if (step == 0 && config.noSpeech in currentLogits.indices) {
                    val noSpeechProb = tokenProb(currentLogits, config.noSpeech)
                    if (noSpeechProb > 0.90f && windowRms < 0.015f) {
                        lowEnergySilence = true
                        break
                    }
                }

                val nextTok = selectNextToken(
                    logits = currentLogits,
                    isFirstGenerated = isFirstGenerated,
                    generated = generated,
                    lastTimestampTok = lastTimestampTok,
                )
                isFirstGenerated = false

                if (nextTok == config.eot) break
                if (nextTok >= config.timestampBegin && nextTok > lastTimestampTok) {
                    lastTimestampTok = nextTok
                }
                generated += nextTok
                if (hasRunawayRepetition(generated) || offset >= config.nTextCtx - 1) break

                currentLogits = runSingleTokenStep(
                    token = nextTok.toLong(),
                    offset = offset,
                    selfKBuf = selfKBuf,
                    selfVBuf = selfVBuf,
                    cacheShape = cacheShape,
                    crossK = crossK,
                    crossV = crossV,
                )
                offset++
            }

            if (lowEnergySilence || generated.isEmpty()) {
                emptyList()
            } else {
                WhisperTimestampParser.parseSegments(
                    tokens = generated,
                    timestampBegin = config.timestampBegin,
                    eot = config.eot,
                    vocab = vocab,
                    maxWindowSec = durationSec,
                )
            }
        }
    }

    private fun resolveTensor(result: OrtSession.Result, name: String?, fallbackIdx: Int): OnnxTensor {
        val byName = name?.let { result.get(it).orElse(null) as? OnnxTensor }
        return byName ?: (result[fallbackIdx] as OnnxTensor)
    }

    private fun runSingleTokenStep(
        token: Long,
        offset: Long,
        selfKBuf: FloatBuffer,
        selfVBuf: FloatBuffer,
        cacheShape: LongArray,
        crossK: OnnxTensor,
        crossV: OnnxTensor,
    ): FloatArray {
        selfKBuf.rewind()
        selfVBuf.rewind()
        val tokBuf = directLongBuffer(longArrayOf(token))
        val offBuf = directLongBuffer(longArrayOf(offset))

        return OnnxTensor.createTensor(env, tokBuf, longArrayOf(1L, 1L)).use { tokTensor ->
            OnnxTensor.createTensor(env, offBuf, longArrayOf(1L)).use { offTensor ->
                OnnxTensor.createTensor(env, selfKBuf, cacheShape).use { kTensor ->
                    OnnxTensor.createTensor(env, selfVBuf, cacheShape).use { vTensor ->
                        val inputs = mapOf(
                            tokensName to tokTensor,
                            selfKName to kTensor,
                            selfVName to vTensor,
                            crossKName to crossK,
                            crossVName to crossV,
                            offsetName to offTensor,
                        )
                        decoder.run(inputs).use { out ->
                            val logitsTensor = resolveTensor(out, decLogitsName, 0)
                            val outKTensor = resolveTensor(out, decOutKName, 1)
                            val outVTensor = resolveTensor(out, decOutVName, 2)

                            val logitsInfo = (logitsTensor.info as TensorInfo).shape
                            val nVocab = logitsInfo.last().toInt()
                            val seqLen = if (logitsInfo.size >= 2) logitsInfo[logitsInfo.size - 2].toInt() else 1
                            val lBuf = logitsTensor.floatBuffer.duplicate().apply { rewind() }
                            val rowStart = max(0, seqLen - 1) * nVocab
                            val lastRow = FloatArray(nVocab)
                            lBuf.position(rowStart)
                            lBuf.get(lastRow, 0, nVocab)

                            copyFloatTensorInto(outKTensor, selfKBuf)
                            copyFloatTensorInto(outVTensor, selfVBuf)
                            lastRow
                        }
                    }
                }
            }
        }
    }

    private fun copyFloatTensorInto(src: OnnxTensor, dst: FloatBuffer) {
        val fb = src.floatBuffer.duplicate().apply { rewind() }
        dst.clear()
        val limit = min(dst.capacity(), fb.remaining())
        fb.limit(limit)
        dst.put(fb)
        dst.rewind()
    }

    private fun selectNextToken(
        logits: FloatArray,
        isFirstGenerated: Boolean,
        generated: List<Int>,
        lastTimestampTok: Int,
    ): Int {
        val tsBegin = config.timestampBegin
        val nVocab = logits.size
        if (nVocab == 0 || tsBegin >= nVocab) return config.eot
        val maxTs = min(nVocab - 1, tsBegin + 1500)

        // Force first generated token to be an initial timestamp within the first 10 seconds
        if (isFirstGenerated) {
            var bestTs = tsBegin
            var bestVal = Float.NEGATIVE_INFINITY
            for (id in tsBegin..min(maxTs, tsBegin + 500)) {
                if (logits[id] > bestVal) {
                    bestVal = logits[id]
                    bestTs = id
                }
            }
            return bestTs
        }

        val lastWasTimestamp = generated.lastOrNull()?.let { it >= tsBegin } == true
        val penultimateWasTimestamp = generated.size >= 2 && generated[generated.size - 2] >= tsBegin

        // Suppress special control tokens
        val safeEot = config.eot.coerceIn(0, nVocab - 1)
        var bestTextId = safeEot
        var bestTextLogit = logits[safeEot]
        for (id in 0 until tsBegin) {
            if (isSuppressedControl(id)) continue
            val v = logits[id]
            if (v > bestTextLogit) {
                bestTextLogit = v
                bestTextId = id
            }
        }

        // If the previous two tokens were both timestamps (e.g. <|0.00|><|2.00|>), must generate text or EOT
        if (lastWasTimestamp && penultimateWasTimestamp) {
            return bestTextId
        }

        // Best allowed non-decreasing timestamp token
        val minTsAllowed = max(tsBegin, lastTimestampTok + if (lastWasTimestamp) 0 else 1)
        if (minTsAllowed > maxTs) return bestTextId
        var bestTsId = minTsAllowed
        var bestTsLogit = Float.NEGATIVE_INFINITY
        for (id in minTsAllowed..maxTs) {
            if (logits[id] > bestTsLogit) {
                bestTsLogit = logits[id]
                bestTsId = id
            }
        }

        // Compare combined log-probability mass of timestamps vs best text token (standard Whisper rule)
        var maxAll = bestTextLogit
        if (bestTsLogit > maxAll) maxAll = bestTsLogit
        var tsExpSum = 0.0
        for (id in minTsAllowed..maxTs) {
            tsExpSum += exp((logits[id] - maxAll).toDouble())
        }
        val tsLogSumProb = ln(max(tsExpSum, 1e-30)) + maxAll

        return if (!lastWasTimestamp && tsLogSumProb > bestTextLogit) {
            bestTsId
        } else if (bestTsLogit > bestTextLogit && !lastWasTimestamp) {
            bestTsId
        } else {
            bestTextId
        }
    }

    private fun isSuppressedControl(id: Int): Boolean {
        if (id == config.eot) return false
        if (id == config.sot || id == config.translate || id == config.transcribe ||
            id == config.noTimestamps || id == config.noSpeech
        ) return true
        // Suppress blank / SOT-prev / language range between 50258 and 50363
        return id in 50258..config.noTimestamps
    }

    private fun hasRunawayRepetition(tokens: List<Int>): Boolean {
        val textOnly = tokens.filter { it < 50257 }
        val n = textOnly.size
        if (n >= 6 && textOnly.subList(n - 6, n).distinct().size == 1) return true
        if (n >= 12) {
            val a = textOnly.subList(n - 4, n)
            val b = textOnly.subList(n - 8, n - 4)
            val c = textOnly.subList(n - 12, n - 8)
            if (a == b && b == c) return true
        }
        return false
    }

    private fun tokenProb(logits: FloatArray, tokenId: Int): Float {
        var maxL = Float.NEGATIVE_INFINITY
        for (v in logits) if (v > maxL) maxL = v
        var sumExp = 0.0
        for (v in logits) sumExp += exp((v - maxL).toDouble())
        return (exp((logits[tokenId] - maxL).toDouble()) / max(sumExp, 1e-30)).toFloat()
    }

    override fun close() {
        runCatching { encoder.close() }
        runCatching { decoder.close() }
    }

    companion object {
        internal fun buildRemainingPromptTokens(
            config: Config,
            language: String,
            sotLogits: FloatArray,
        ): List<Int> {
            if (!config.isMultilingual) {
                return listOf(config.transcribe)
            }
            val requested = language.lowercase().trim()
            val explicitLang = if (requested.isNotEmpty() && requested != "auto") {
                config.langToId[requested]
            } else {
                null
            }
            val langToken = explicitLang ?: pickBestLanguageToken(config, sotLogits)
            return listOf(langToken, config.transcribe)
        }

        internal fun pickBestLanguageToken(config: Config, logits: FloatArray): Int {
            if (config.langToId.isEmpty()) return 50259
            var bestTok = 50259
            var bestVal = Float.NEGATIVE_INFINITY
            for ((_, tokId) in config.langToId) {
                if (tokId in logits.indices && logits[tokId] > bestVal) {
                    bestVal = logits[tokId]
                    bestTok = tokId
                }
            }
            return bestTok
        }

        fun open(modelId: String, dir: File): WhisperEngine {
            val prefix = when (modelId) {
                "whisper-tiny" -> "tiny"
                "whisper-base" -> "base"
                "whisper-small" -> "small"
                "whisper-medium" -> "medium"
                else -> "base"
            }
            val encFile = File(dir, "$prefix-encoder.int8.onnx")
            val decFile = File(dir, "$prefix-decoder.int8.onnx")
            val tokFile = File(dir, "$prefix-tokens.txt")
            if (!encFile.isFile || !decFile.isFile || !tokFile.isFile) {
                throw MobileException("Speech model files aren't downloaded yet.")
            }

            val env = OrtEnvironment.getEnvironment()
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(threads)
            }
            var encoder: OrtSession? = null
            var decoder: OrtSession? = null
            return try {
                encoder = env.createSession(encFile.absolutePath, opts)
                decoder = env.createSession(decFile.absolutePath, opts)
                val vocab = WhisperVocab.load(tokFile)
                val cfg = parseConfig(encoder.metadata.customMetadata, modelId)
                WhisperEngine(env, encoder, decoder, vocab, cfg)
            } catch (e: Throwable) {
                runCatching { encoder?.close() }
                runCatching { decoder?.close() }
                throw MobileException("Could not start speech model: ${e.message ?: "invalid model"}")
            } finally {
                runCatching { opts.close() }
            }
        }

        internal fun parseConfig(meta: Map<String, String>, modelId: String): Config {
            val (defaultLayers, defaultState) = when (modelId) {
                "whisper-tiny" -> 4 to 384
                "whisper-small" -> 12 to 768
                "whisper-medium" -> 24 to 1024
                else -> 6 to 512 // whisper-base
            }
            val codes = meta["all_language_codes"]?.split(',')?.map { it.trim() }.orEmpty()
            val toks = meta["all_language_tokens"]?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()
            val langMap = if (codes.isNotEmpty() && codes.size == toks.size) {
                codes.zip(toks).toMap()
            } else {
                DEFAULT_LANG_TOKENS
            }
            val isMulti = (meta["is_multilingual"]?.toIntOrNull() ?: 1) != 0
            val sotSeq = meta["sot_sequence"]?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()
            return Config(
                nMels = meta["n_mels"]?.toIntOrNull() ?: 80,
                nAudioCtx = meta["n_audio_ctx"]?.toIntOrNull() ?: 1500,
                nTextLayer = meta["n_text_layer"]?.toIntOrNull() ?: defaultLayers,
                nTextCtx = meta["n_text_ctx"]?.toIntOrNull() ?: 448,
                nTextState = meta["n_text_state"]?.toIntOrNull() ?: defaultState,
                sot = meta["sot"]?.toIntOrNull() ?: 50258,
                eot = meta["eot"]?.toIntOrNull() ?: 50257,
                translate = meta["translate"]?.toIntOrNull() ?: 50358,
                transcribe = meta["transcribe"]?.toIntOrNull() ?: 50359,
                noTimestamps = meta["no_timestamps"]?.toIntOrNull() ?: 50363,
                noSpeech = meta["no_speech"]?.toIntOrNull() ?: 50362,
                isMultilingual = isMulti,
                langToId = langMap,
                sotSequence = sotSeq,
            )
        }

        private val DEFAULT_LANG_TOKENS = mapOf(
            "en" to 50259, "zh" to 50260, "de" to 50261, "es" to 50262, "ru" to 50263,
            "ko" to 50264, "fr" to 50265, "ja" to 50266, "pt" to 50267, "tr" to 50268,
            "pl" to 50269, "ca" to 50270, "nl" to 50271, "ar" to 50272, "sv" to 50273,
            "it" to 50274, "id" to 50275, "hi" to 50276, "fi" to 50277, "vi" to 50278,
            "he" to 50279, "uk" to 50280,
        )

        private fun directFloatBuffer(arr: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(arr)
                rewind()
            }

        private fun directZeroFloatBuffer(count: Int): FloatBuffer =
            ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

        private fun directLongBuffer(arr: LongArray): LongBuffer =
            ByteBuffer.allocateDirect(arr.size * 8).order(ByteOrder.nativeOrder()).asLongBuffer().apply {
                put(arr)
                rewind()
            }
    }
}
