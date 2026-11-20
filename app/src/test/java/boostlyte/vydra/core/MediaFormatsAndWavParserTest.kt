package boostlyte.vydra.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaFormatsAndWavParserTest {

    private fun intLE(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun shortLE(v: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()

    private fun buildFmtPayload(
        audioFormat: Int,
        channels: Int,
        sampleRate: Int,
        bitsPerSample: Int,
    ): ByteArray {
        val blockAlign = channels * (bitsPerSample / 8)
        val byteRate = sampleRate * blockAlign
        return ByteArrayOutputStream().apply {
            write(shortLE(audioFormat))
            write(shortLE(channels))
            write(intLE(sampleRate))
            write(intLE(byteRate))
            write(shortLE(blockAlign))
            write(shortLE(bitsPerSample))
        }.toByteArray()
    }

    private fun buildWav(chunks: List<Pair<String, ByteArray>>): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WAVE".toByteArray(Charsets.US_ASCII))
        for ((id, payload) in chunks) {
            body.write(id.toByteArray(Charsets.US_ASCII))
            body.write(intLE(payload.size))
            body.write(payload)
            if ((payload.size and 1) == 1) body.write(0) // RIFF even-byte padding
        }
        val bodyBytes = body.toByteArray()
        return ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(Charsets.US_ASCII))
            write(intLE(bodyBytes.size))
            write(bodyBytes)
        }.toByteArray()
    }

    @Test
    fun parsesStandard44BytePcm16Wav() {
        val pcm = ByteArrayOutputStream().apply {
            write(shortLE(16384))
            write(shortLE(-16384))
        }.toByteArray()
        val wav = buildWav(
            listOf(
                "fmt " to buildFmtPayload(audioFormat = 1, channels = 2, sampleRate = 48_000, bitsPerSample = 16),
                "data" to pcm,
            ),
        )
        val decoded = WavParser.decodeToStereoFloat(wav)
        assertNotNull(decoded)
        val (rate, samples) = decoded!!
        assertEquals(48_000, rate)
        assertEquals(2, samples.size)
        assertEquals(0.5f, samples[0], 1e-4f)
        assertEquals(-0.5f, samples[1], 1e-4f)
    }

    @Test
    fun parsesNonStandardChunksAndOddPaddingBeforeData() {
        val pcm = ByteArrayOutputStream().apply {
            write(shortLE(8192))
        }.toByteArray()
        val wav = buildWav(
            listOf(
                "JUNK" to byteArrayOf(1, 2, 3), // odd length triggers pad byte
                "fmt " to buildFmtPayload(audioFormat = 1, channels = 1, sampleRate = 44_100, bitsPerSample = 16),
                "LIST" to "INFOhello".toByteArray(Charsets.US_ASCII), // odd length too
                "fact" to intLE(1),
                "data" to pcm,
            ),
        )
        val decoded = WavParser.decodeToStereoFloat(wav)
        assertNotNull(decoded)
        val (rate, samples) = decoded!!
        assertEquals(44_100, rate)
        assertEquals(2, samples.size)
        assertEquals(0.25f, samples[0], 1e-4f)
        assertEquals(0.25f, samples[1], 1e-4f)
    }

    @Test
    fun parses24BitAndFloat32Wav() {
        // 24-bit signed little-endian: 0x400000 = 4194304 = 0.5 * 8388608
        val pcm24 = byteArrayOf(0x00, 0x00, 0x40)
        val wav24 = buildWav(
            listOf(
                "fmt " to buildFmtPayload(audioFormat = 1, channels = 1, sampleRate = 16_000, bitsPerSample = 24),
                "data" to pcm24,
            ),
        )
        val dec24 = WavParser.decodeToStereoFloat(wav24)
        assertNotNull(dec24)
        assertEquals(16_000, dec24!!.first)
        assertEquals(0.5f, dec24.second[0], 1e-4f)

        // 32-bit IEEE float (audioFormat = 3)
        val floatPayload = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(-0.75f).array()
        val wavFloat = buildWav(
            listOf(
                "fmt " to buildFmtPayload(audioFormat = 3, channels = 1, sampleRate = 48_000, bitsPerSample = 32),
                "data" to floatPayload,
            ),
        )
        val decFloat = WavParser.decodeToStereoFloat(wavFloat)
        assertNotNull(decFloat)
        assertEquals(48_000, decFloat!!.first)
        assertEquals(-0.75f, decFloat.second[0], 1e-5f)
    }

    @Test
    fun mediaProberCoversBroadAudioAndVideoExtensions() {
        val expectedAudio = listOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "wma", "amr", "aiff", "mka", "3ga", "pcm")
        for (ext in expectedAudio) {
            assertTrue("Expected audio ext '$ext' supported", ext in MediaProber.audioExt)
        }
        val expectedVideo = listOf("mp4", "mov", "mkv", "webm", "3gp", "m4v", "avi", "ts", "mts", "m2ts", "flv", "wmv", "mpg", "mpeg", "ogv")
        for (ext in expectedVideo) {
            assertTrue("Expected video ext '$ext' supported", ext in MediaProber.videoExt)
        }
    }

    @Test
    fun streamsLongWavPastTenSecondsWithoutTruncation() {
        val sampleRate = 16_000
        val totalSeconds = 14
        val totalFrames = sampleRate * totalSeconds
        // First 11s silent, seconds 11..14 have 0.5 amplitude (PCM16 = 16384)
        val pcm = ByteArray(totalFrames * 2)
        val quietEnd = sampleRate * 11
        for (i in quietEnd until totalFrames) {
            pcm[i * 2] = (16384 and 0xFF).toByte()
            pcm[i * 2 + 1] = ((16384 ushr 8) and 0xFF).toByte()
        }
        val wavBytes = buildWav(
            listOf(
                "fmt " to buildFmtPayload(audioFormat = 1, channels = 1, sampleRate = sampleRate, bitsPerSample = 16),
                "data" to pcm,
            ),
        )
        val tmpDir = Files.createTempDirectory("vydra_long_wav_test").toFile()
        val wavFile = java.io.File(tmpDir, "long_test.wav")
        try {
            wavFile.writeBytes(wavBytes)
            val meta = WavParser.parseMetadata(wavFile)
            assertNotNull(meta)
            assertTrue(WavParser.isUncompressedPcm(meta!!))
            assertEquals(totalFrames.toLong(), meta.totalFrames)

            // Read window strictly past 10s (at 12.0s)
            val win = WavParser.readStereoFloatWindow(
                file = wavFile,
                meta = meta,
                startSrcFrame = (sampleRate * 12).toLong(),
                srcFrameCount = 512,
            )
            assertNotNull(win)
            assertEquals(512 * 2, win!!.size)
            assertEquals(0.5f, win[0], 1e-4f)
            assertEquals(0.5f, win[1], 1e-4f)

            // Verify Renderer.mix at 12.0s (beyond old 10s cap) mixes real audio
            val s = MobileSession()
            s.start(tmpDir.absolutePath)
            s.newProject("LongWavTest", 1080u, 1920u, 30u)
            val ids = s.addAudio(listOf(wavFile.absolutePath))
            assertEquals(1, ids.size)
            val r = s.renderer()
            val mixedBytes = r.mix(start = 12L * 48_000L, frames = 48_000u)
            assertEquals(48_000 * 8, mixedBytes.size)
            val bb = ByteBuffer.wrap(mixedBytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0.5f, bb.getFloat(1000 * 4), 1e-3f)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun detectsWaveBytesAndMisnamedWaveFiles() {
        val wav = buildWav(
            listOf(
                "fmt " to buildFmtPayload(audioFormat = 3, channels = 1, sampleRate = 24_000, bitsPerSample = 32),
                "data" to ByteArray(4),
            ),
        )
        assertTrue(WavParser.isWaveBytes(wav))
        assertTrue(!WavParser.isWaveBytes("ID3\u0003\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray()))

        val tmpDir = Files.createTempDirectory("vydra_is_wave_test").toFile()
        try {
            val misnamed = java.io.File(tmpDir, "preview.bin").apply { writeBytes(wav) }
            val notWav = java.io.File(tmpDir, "other.wav").apply { writeBytes(ByteArray(64) { 0x22 }) }
            assertTrue(WavParser.isWaveFile(misnamed))
            assertTrue(!WavParser.isWaveFile(notWav))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun wavMetadataIgnoresMismatchedByteRateForDuration() {
        val sampleRate = 48_000
        val seconds = 4
        val channels = 2
        val bitsPerSample = 16
        val blockAlign = channels * (bitsPerSample / 8)
        val totalFrames = sampleRate * seconds
        val pcmData = ByteArray(totalFrames * blockAlign)

        // Intentionally double byteRate in the fmt header (common in broken muxers/recorders)
        val doubledByteRate = sampleRate * blockAlign * 2
        val fmtPayload = ByteArrayOutputStream().apply {
            write(shortLE(1))
            write(shortLE(channels))
            write(intLE(sampleRate))
            write(intLE(doubledByteRate))
            write(shortLE(blockAlign))
            write(shortLE(bitsPerSample))
        }.toByteArray()

        val wav = buildWav(listOf("fmt " to fmtPayload, "data" to pcmData))
        val tmpDir = Files.createTempDirectory("vydra_wav_byterate_test").toFile()
        try {
            val f = java.io.File(tmpDir, "doubled_byterate.wav").apply { writeBytes(wav) }
            val meta = WavParser.parseMetadata(f)
            assertNotNull(meta)
            assertEquals(totalFrames.toLong(), meta!!.totalFrames)
            assertEquals(seconds.toDouble(), meta.durationSec, 1e-4)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
