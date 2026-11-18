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
        val dataOffset: Int,
        val dataSize: Int,
    ) {
        val durationSec: Double
            get() {
                val br = max(1, byteRate)
                return dataSize.toDouble() / br.toDouble()
            }
    }

    fun parseMetadata(file: File): WavMetadata? {
        if (!file.isFile || file.length() < 44L) return null
        val maxHeaderRead = min(file.length(), 1024L * 1024L).toInt()
        val head = ByteArray(maxHeaderRead)
        val n = file.inputStream().use { it.read(head) }
        return parseHeaderBytes(head, n, file.length().toInt())
    }

    fun parseHeaderBytes(bytes: ByteArray, availableLen: Int = bytes.size, totalFileLen: Int = availableLen): WavMetadata? {
        if (availableLen < 36) return null
        if (!matchesTag(bytes, 0, "RIFF") || !matchesTag(bytes, 8, "WAVE")) return null

        var audioFormat = -1
        var channels = 0
        var sampleRate = 0
        var byteRate = 0
        var bitsPerSample = 0
        var dataOffset = -1
        var dataSize = 0

        var pos = 12
        while (pos + 8 <= availableLen) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = readIntLE(bytes, pos + 4)
            if (chunkSize < 0) break
            val payloadStart = pos + 8

            when (id) {
                "fmt " -> {
                    if (payloadStart + 16 > availableLen) break
                    audioFormat = readUShortLE(bytes, payloadStart)
                    channels = readUShortLE(bytes, payloadStart + 2)
                    sampleRate = readIntLE(bytes, payloadStart + 4)
                    byteRate = readIntLE(bytes, payloadStart + 8)
                    bitsPerSample = readUShortLE(bytes, payloadStart + 14)
                    // Handle WAVE_FORMAT_EXTENSIBLE (0xFFFE) subformat GUID
                    if (audioFormat == 0xFFFE && chunkSize >= 40 && payloadStart + 26 <= availableLen) {
                        val subFmt = readUShortLE(bytes, payloadStart + 24)
                        if (subFmt == 1 || subFmt == 3) {
                            audioFormat = subFmt
                        }
                    }
                }
                "data" -> {
                    dataOffset = payloadStart
                    val maxPossible = max(0, totalFileLen - dataOffset)
                    dataSize = if (chunkSize > 0) min(chunkSize, maxPossible) else maxPossible
                    break
                }
            }

            // RIFF chunks are word-aligned (even byte boundary)
            val padded = chunkSize + (chunkSize and 1)
            val next = payloadStart.toLong() + padded.toLong()
            if (next <= pos || next > Int.MAX_VALUE) break
            pos = next.toInt()
        }

        if (audioFormat < 0 || channels <= 0 || sampleRate <= 0 || dataOffset < 0) return null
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

    fun decodeToStereoFloat(bytes: ByteArray): Pair<Int, FloatArray>? {
        val meta = parseHeaderBytes(bytes, bytes.size, bytes.size) ?: return null
        if (meta.audioFormat != 1 && meta.audioFormat != 3) return null // compressed ADPCM/ALAW -> let MediaCodec decode

        val bytesPerSample = when (meta.bitsPerSample) {
            8 -> 1
            16 -> 2
            24 -> 3
            32 -> 4
            else -> return null
        }
        val frameBytes = bytesPerSample * meta.channels
        val usableBytes = min(meta.dataSize, max(0, bytes.size - meta.dataOffset))
        val frames = usableBytes / frameBytes
        if (frames <= 0) return null

        val stereo = FloatArray(frames * 2)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var off = meta.dataOffset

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
        return meta.sampleRate to stereo
    }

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
