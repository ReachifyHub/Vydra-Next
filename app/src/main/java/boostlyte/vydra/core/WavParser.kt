package boostlyte.vydra.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * Spec-compliant RIFF/WAVE chunk scanner supporting arbitrary chunk orderings
 * (`JUNK`, `LIST`, `bext`, `fact`, `iXML`, etc. before `data`) and 8/16/24/32-bit PCM
 * plus 32-bit IEEE float audio formats.
 */
internal object WavParser {
    data class WavMetadata(
        val audioFormat: Int,
        val channels: Int,
        val sampleRate: Int,
        val byteRate: Int,
        val bitsPerSample: Int,
        val dataOffset: Long,
        val dataSize: Long,
    ) {
        val bytesPerSample: Int get() = max(1, bitsPerSample / 8)
        val frameBytes: Int get() = bytesPerSample * max(1, channels)
        val totalFrames: Long get() = dataSize / frameBytes.toLong().coerceAtLeast(1L)
        val durationSec: Double
            get() {
                if ((audioFormat == 1 || audioFormat == 3) && channels > 0 && sampleRate > 0 && bitsPerSample >= 8) {
                    return totalFrames.toDouble() / sampleRate.toDouble()
                }
                val br = max(1, byteRate)
                return dataSize.toDouble() / br.toDouble()
            }
    }

    fun isWaveBytes(bytes: ByteArray): Boolean =
        bytes.size >= 12 && matchesTag(bytes, 0, "RIFF") && matchesTag(bytes, 8, "WAVE")

    fun isWaveFile(file: File): Boolean {
        if (!file.isFile || file.length() < 44L) return false
        val head = ByteArray(12)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        return n >= 12 && isWaveBytes(head)
    }

    fun parseMetadata(file: File): WavMetadata? {
        if (!file.isFile || file.length() < 44L) return null
        val maxHeaderRead = min(file.length(), 1024L * 1024L).toInt()
        val head = ByteArray(maxHeaderRead)
        val n = file.inputStream().use { it.read(head) }
        return parseHeaderBytes(head, n, file.length())
    }

    fun parseHeaderBytes(bytes: ByteArray, availableLen: Int = bytes.size, totalFileLen: Long = availableLen.toLong()): WavMetadata? {
        if (availableLen < 36) return null
        if (!matchesTag(bytes, 0, "RIFF") || !matchesTag(bytes, 8, "WAVE")) return null

        var audioFormat = -1
        var channels = 0
        var sampleRate = 0
        var byteRate = 0
        var bitsPerSample = 0
        var dataOffset = -1L
        var dataSize = 0L

        var pos = 12
        while (pos + 8 <= availableLen) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSizeU = readUIntLE(bytes, pos + 4)
            val payloadStart = pos + 8L

            when (id) {
                "fmt " -> {
                    if (payloadStart + 16 > availableLen) break
                    val ps = payloadStart.toInt()
                    audioFormat = readUShortLE(bytes, ps)
                    channels = readUShortLE(bytes, ps + 2)
                    sampleRate = readIntLE(bytes, ps + 4)
                    byteRate = readIntLE(bytes, ps + 8)
                    bitsPerSample = readUShortLE(bytes, ps + 14)
                    // Handle WAVE_FORMAT_EXTENSIBLE (0xFFFE) subformat GUID
                    if (audioFormat == 0xFFFE && chunkSizeU >= 40L && payloadStart + 26 <= availableLen) {
                        val subFmt = readUShortLE(bytes, ps + 24)
                        if (subFmt == 1 || subFmt == 3) {
                            audioFormat = subFmt
                        }
                    }
                }
                "data" -> {
                    dataOffset = payloadStart
                    val maxPossible = max(0L, totalFileLen - dataOffset)
                    dataSize = if (chunkSizeU > 0L) min(chunkSizeU, maxPossible) else maxPossible
                    break
                }
            }

            // RIFF chunks are word-aligned (even byte boundary)
            val padded = chunkSizeU + (chunkSizeU and 1L)
            val next = payloadStart + padded
            if (next <= pos || next > availableLen.toLong()) break
            pos = next.toInt()
        }

        if (audioFormat < 0 || channels <= 0 || sampleRate <= 0 || dataOffset < 0L) return null
        val effectiveByteRate = if (byteRate > 0) byteRate else sampleRate * channels * max(1, bitsPerSample / 8)
        return WavMetadata(
            audioFormat = audioFormat,
            channels = channels,
            sampleRate = sampleRate,
            byteRate = effectiveByteRate,
            bitsPerSample = bitsPerSample,
            dataOffset = dataOffset,
            dataSize = dataSize,
        )
    }

    fun isUncompressedPcm(meta: WavMetadata): Boolean =
        (meta.audioFormat == 1 || meta.audioFormat == 3) &&
            meta.bitsPerSample in intArrayOf(8, 16, 24, 32) &&
            meta.channels > 0 &&
            meta.sampleRate > 0

    /**
     * Streams a bounded slice `[startSrcFrame, startSrcFrame + srcFrameCount)` directly from disk
     * into an interleaved stereo float array (`frames * 2`), without loading the full WAV file.
     */
    fun readStereoFloatWindow(
        file: File,
        meta: WavMetadata,
        startSrcFrame: Long,
        srcFrameCount: Int,
    ): FloatArray? {
        if (!isUncompressedPcm(meta) || srcFrameCount <= 0) return null
        val totalFrames = meta.totalFrames
        if (startSrcFrame < 0L || startSrcFrame >= totalFrames) return FloatArray(0)
        val count = min(srcFrameCount.toLong(), totalFrames - startSrcFrame).toInt()
        if (count <= 0) return FloatArray(0)

        val frameBytes = meta.frameBytes
        val byteCount = count * frameBytes
        val raw = ByteArray(byteCount)
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(meta.dataOffset + startSrcFrame * frameBytes.toLong())
            var readTotal = 0
            while (readTotal < byteCount) {
                val n = raf.read(raw, readTotal, byteCount - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            val actualFrames = readTotal / frameBytes
            if (actualFrames <= 0) return FloatArray(0)
            return decodeRawPcmToStereoFloat(raw, 0, actualFrames, meta)
        }
    }

    fun decodeToStereoFloat(bytes: ByteArray): Pair<Int, FloatArray>? {
        val meta = parseHeaderBytes(bytes, bytes.size, bytes.size.toLong()) ?: return null
        if (!isUncompressedPcm(meta)) return null // compressed ADPCM/ALAW -> let MediaCodec decode

        val frameBytes = meta.frameBytes
        val usableBytes = min(meta.dataSize, max(0L, bytes.size.toLong() - meta.dataOffset)).toInt()
        val frames = usableBytes / frameBytes
        if (frames <= 0) return null

        val stereo = decodeRawPcmToStereoFloat(bytes, meta.dataOffset.toInt(), frames, meta)
        return meta.sampleRate to stereo
    }

    private fun decodeRawPcmToStereoFloat(
        bytes: ByteArray,
        startOffset: Int,
        frames: Int,
        meta: WavMetadata,
    ): FloatArray {
        val bytesPerSample = meta.bytesPerSample
        val frameBytes = meta.frameBytes
        val stereo = FloatArray(frames * 2)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var off = startOffset

        fun readSample(byteIdx: Int): Float = when {
            meta.audioFormat == 3 && meta.bitsPerSample == 32 -> bb.getFloat(byteIdx)
            meta.bitsPerSample == 8 -> ((bytes[byteIdx].toInt() and 0xFF) - 128) / 128f
            meta.bitsPerSample == 16 -> bb.getShort(byteIdx) / 32768f
            meta.bitsPerSample == 24 -> {
                val b0 = bytes[byteIdx].toInt() and 0xFF
                val b1 = bytes[byteIdx + 1].toInt() and 0xFF
                val b2 = bytes[byteIdx + 2].toInt() // keep sign
                val s24 = (b2 shl 16) or (b1 shl 8) or b0
                s24 / 8_388_608f
            }
            meta.bitsPerSample == 32 -> bb.getInt(byteIdx) / 2_147_483_648f
            else -> 0f
        }

        for (i in 0 until frames) {
            val l = readSample(off)
            val r = if (meta.channels >= 2) readSample(off + bytesPerSample) else l
            stereo[i * 2] = l
            stereo[i * 2 + 1] = r
            off += frameBytes
        }
        return stereo
    }

    private fun readUIntLE(b: ByteArray, off: Int): Long =
        readIntLE(b, off).toLong() and 0xFFFFFFFFL

    private fun matchesTag(b: ByteArray, off: Int, tag: String): Boolean {
        if (off + 4 > b.size) return false
        return b[off] == tag[0].code.toByte() &&
            b[off + 1] == tag[1].code.toByte() &&
            b[off + 2] == tag[2].code.toByte() &&
            b[off + 3] == tag[3].code.toByte()
    }

    private fun readUShortLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
}
