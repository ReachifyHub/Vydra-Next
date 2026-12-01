package boostlyte.vydra.core

import boostlyte.vydra.engine.ModelDownloads
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineKokoroTtsTest {

    @Test
    fun kokoroModelsTracksBothFastAndStudioProPackagesAndLexicons() {
        val prevRoot = SpeechRuntime.dataRootDir
        val tempRoot = Files.createTempDirectory("vydra_kokoro_test").toFile()
        try {
            SpeechRuntime.dataRootDir = tempRoot.absolutePath
            val initial = kokoroModels()
            assertEquals(listOf(KokoroModelFiles.FAST_MODEL_ID, KokoroModelFiles.QUALITY_MODEL_ID), initial.map { it.id })
            for (pkg in initial) {
                assertFalse(pkg.installed)
                assertTrue(pkg.missing > 0uL)
                assertTrue(pkg.files.single().extract)
            }

            // Simulate Studio Pro v1.0 unpacked with lexicons
            val proPkg = initial.last()
            val proDir = File(proPkg.dir).apply { mkdirs() }
            File(proDir, "model.onnx").writeBytes(byteArrayOf(1, 2, 3))
            assertFalse(kokoroModels().last().installed)

            File(proDir, "voices.bin").writeBytes(byteArrayOf(4, 5, 6))
            File(proDir, "tokens.txt").writeText("a 0\n")
            File(proDir, "lexicon-us-en.txt").writeText("hello hh ah l ow\n")
            File(proDir, "lexicon-gb-en.txt").writeText("hello h eh l @U\n")
            File(proDir, "espeak-ng-data").mkdirs()
            File(proDir, KokoroModelFiles.MARKER_FILE).writeText("ok\n")

            val afterPro = kokoroModels().associateBy { it.id }
            assertFalse(afterPro.getValue(KokoroModelFiles.FAST_MODEL_ID).installed)
            assertTrue(afterPro.getValue(KokoroModelFiles.QUALITY_MODEL_ID).installed)
            assertEquals(0uL, afterPro.getValue(KokoroModelFiles.QUALITY_MODEL_ID).missing)

            val resolved = KokoroModelFiles.resolveModelDir(proDir)!!
            assertNotNull(KokoroModelFiles.resolveOnnxFile(resolved))
            val lexicons = KokoroModelFiles.resolveLexiconPaths(resolved)
            assertTrue(lexicons.contains("lexicon-us-en.txt"))
            assertTrue(lexicons.contains("lexicon-gb-en.txt"))
        } finally {
            SpeechRuntime.dataRootDir = prevRoot
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun bothModelTiersHaveUniqueIdsAndValidVoiceIndices() {
        val fast = OfflineKokoroTts.voicesFor(KokoroModelTier.FAST)
        assertEquals(11, fast.size)
        assertEquals(11, fast.map { it.id }.distinct().size)
        assertEquals((0..10).toSet(), fast.map { it.sid }.toSet())

        val pro = OfflineKokoroTts.voicesFor(KokoroModelTier.QUALITY)
        assertEquals(28, pro.size)
        assertEquals(28, pro.map { it.id }.distinct().size)
        assertEquals((0..27).toSet(), pro.map { it.sid }.toSet())

        assertEquals("af_heart", OfflineKokoroTts.defaultVoiceFor(KokoroModelTier.QUALITY).id)
        assertEquals("am_adam", OfflineKokoroTts.findVoice("AM_ADAM", KokoroModelTier.QUALITY).id)
        assertEquals("af_heart", OfflineKokoroTts.findVoice("non_existent", KokoroModelTier.QUALITY).id)
    }

    @Test
    fun scriptNormalizerAndChunkerPreventHallucinationsAndMispronunciations() {
        val raw = """
            **Top 3** tips & tricks that boost retention by 45%—even on a $50 setup!
            Here is a very long unpunctuated explanation that keeps going across many clauses without stopping so we can verify the chunker breaks it safely into bounded spoken phrases with terminal punctuation
        """.trimIndent()
        val normalized = KokoroAudioPostProcessor.normalizeScriptForSpeech(raw)
        assertTrue(normalized.contains("tips and tricks"))
        assertTrue(normalized.contains("45 percent"))
        assertTrue(normalized.contains("50 dollars"))
        assertFalse(normalized.contains("**"))

        val chunks = KokoroAudioPostProcessor.splitTextIntoChunks(raw, maxChars = 85, maxWords = 16)
        assertTrue("Expected multiple chunks", chunks.size >= 4)
        for (chunk in chunks) {
            // Length allows +1 for appended terminal period if missing
            assertTrue("Chunk too long: ${chunk.length} -> $chunk", chunk.length <= 86)
            val words = chunk.split(Regex("\\s+")).filter { it.isNotEmpty() }
            assertTrue("Too many words: ${words.size} -> $chunk", words.size <= 16)
            assertTrue("Chunk must terminate cleanly: $chunk", chunk.last() in charArrayOf('.', '!', '?', ',', ';'))
        }
    }

    @Test
    fun postProcessorSanitizesTrimsUpsamplesAndWritesReadableWav() {
        val sr = 24_000
        val raw = FloatArray(sr) { i ->
            when {
                i < sr / 4 -> 0f
                i == sr / 2 -> Float.NaN
                i > (sr * 3) / 4 -> 0f
                else -> (0.35 * sin(2.0 * PI * 220.0 * i / sr)).toFloat()
            }
        }
        val cleaned = KokoroAudioPostProcessor.sanitizeAndTrimChunk(raw, sr)
        assertTrue("Silence should be trimmed", cleaned.size in (sr / 2 - 500)..(sr * 3 / 4))
        assertTrue("All samples must be finite", cleaned.all { it.isFinite() })

        val pitched = KokoroAudioPostProcessor.applyPitchShiftMono(cleaned, sr, semitones = 1.25)
        assertEquals(cleaned.size, pitched.size)

        val norm = KokoroAudioPostProcessor.normalizePeak(pitched)
        val up = KokoroAudioPostProcessor.upsampleLinear(norm, sr, 48_000)
        assertEquals(norm.size * 2, up.size)

        val outWav = Files.createTempFile("kokoro_post_test", ".wav").toFile()
        try {
            KokoroAudioPostProcessor.writeMonoPcm16Wav(up, 48_000, outWav)
            val decoded = WavParser.decodeToStereoFloat(outWav.readBytes())
            assertNotNull(decoded)
            assertEquals(48_000, decoded!!.first)
            assertEquals(up.size * 2, decoded.second.size)
        } finally {
            outWav.delete()
        }
    }

    @Test
    fun extractTarBz2UnpacksPrefixedArchiveAndBlocksZipSlip() {
        val dir = Files.createTempDirectory("vydra_tarbz2_test").toFile()
        try {
            val archive = File(dir, "test.tar.bz2")
            writeTarBz2(
                archive,
                listOf(
                    "kokoro-multi-lang-v1_0/model.onnx" to byteArrayOf(10, 20, 30),
                    "kokoro-multi-lang-v1_0/espeak-ng-data/phontab" to byteArrayOf(40, 50),
                ),
            )
            val dest = File(dir, "out")
            ModelDownloads.extractTarBz2(archive, dest, stripPrefix = "kokoro-multi-lang-v1_0/")
            assertTrue(File(dest, "model.onnx").isFile)
            assertTrue(File(dest, "espeak-ng-data/phontab").isFile)

            val evilArchive = File(dir, "evil.tar.bz2")
            writeTarBz2(evilArchive, listOf("../outside.txt" to byteArrayOf(1)))
            var blocked = false
            try {
                ModelDownloads.extractTarBz2(evilArchive, File(dir, "safe"), stripPrefix = "")
            } catch (_: IOException) {
                blocked = true
            }
            assertTrue("Path traversal must be blocked", blocked)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sampleCacheFileAndIsVoiceSampleCachedTrackPerTierSampleWavs() {
        val cacheDir = Files.createTempDirectory("vydra_samples_test").toFile()
        try {
            val fastFile = OfflineKokoroTts.sampleCacheFile(cacheDir, "af_bella", KokoroModelTier.FAST)
            val proFile = OfflineKokoroTts.sampleCacheFile(cacheDir, "af_heart", KokoroModelTier.QUALITY)
            assertTrue(fastFile.parentFile?.name == "samples")
            assertEquals("sample_${KokoroModelTier.FAST.id}_af_bella.wav", fastFile.name)
            assertEquals("sample_${KokoroModelTier.QUALITY.id}_af_heart.wav", proFile.name)

            assertFalse(OfflineKokoroTts.isVoiceSampleCached(cacheDir, "af_bella", KokoroModelTier.FAST))

            // Header-only (<= 44 bytes) must not count as a cached sample
            fastFile.parentFile?.mkdirs()
            fastFile.writeBytes(ByteArray(44))
            assertFalse(OfflineKokoroTts.isVoiceSampleCached(cacheDir, "af_bella", KokoroModelTier.FAST))

            // Valid PCM-16 WAV > 44 bytes counts as cached and blank preview hits it directly
            KokoroAudioPostProcessor.writeMonoPcm16Wav(FloatArray(240) { 0.1f }, 48_000, fastFile)
            assertTrue(OfflineKokoroTts.isVoiceSampleCached(cacheDir, "af_bella", KokoroModelTier.FAST))
            assertFalse(OfflineKokoroTts.isVoiceSampleCached(cacheDir, "af_bella", KokoroModelTier.QUALITY))

            var progressHit = false
            val resolved = OfflineKokoroTts.generatePreviewWav(
                voiceId = "af_bella",
                sampleText = "   ",
                pace = 1.0,
                pitchStep = 0,
                cacheDir = cacheDir,
                tier = KokoroModelTier.FAST,
                onChunkProgress = { done, total ->
                    if (done == 1 && total == 1) progressHit = true
                },
            )
            assertEquals(fastFile.absolutePath, resolved.absolutePath)
            assertTrue(progressHit)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun scriptNormalizerHandlesUrlsBulletsAbbreviationsAndPunctuationRuns() {
        val raw = """
            • First item e.g. check https://www.vydra-editor.netlify.app!!
            - Second vs. third i.e. why???
            1) Ordered step....
        """.trimIndent()
        val normalized = KokoroAudioPostProcessor.normalizeScriptForSpeech(raw)
        assertFalse(normalized.contains("•"))
        assertFalse(normalized.contains("https://"))
        assertFalse(normalized.contains("www."))
        assertTrue(normalized.contains("vydra-editor.netlify.app"))
        assertTrue(normalized.contains("for example"))
        assertTrue(normalized.contains("versus"))
        assertTrue(normalized.contains("that is"))
        assertFalse(normalized.contains("!!"))
        assertFalse(normalized.contains("???"))
        assertFalse(normalized.contains("...."))
    }

    @Test
    fun splitTextIntoTimedChunksAssignsContextPausesAndSkipsNoiseOnlyFragments() {
        val raw = """
            Hook clause, that continues into a long explanation with plenty of extra words so the comma splits first.

            ---
            ...

            New paragraph starts cleanly.
        """.trimIndent()
        val timed = KokoroAudioPostProcessor.splitTextIntoTimedChunks(raw, maxChars = 75, maxWords = 14)
        assertTrue("Expected at least 3 spoken chunks", timed.size >= 3)
        assertTrue("Symbol-only chunks must be skipped", timed.none { it.text.contains("---") || it.text == "..." })

        val commaChunk = timed.firstOrNull { it.text.endsWith(",") }
        assertNotNull("Expected a clause ending in comma", commaChunk)
        assertEquals(75, commaChunk!!.pauseAfterMs)

        val paragraphBoundary = timed.dropLast(1).firstOrNull { it.pauseAfterMs == 320 }
        assertNotNull("Expected 320 ms pause at paragraph boundary", paragraphBoundary)
        assertEquals(185, timed.last().pauseAfterMs)
    }

    @Test
    fun masterSpeechAudioAndUpsampleCubicAndAtomicWavWorkCleanly() {
        val sr = 24_000
        val wave = FloatArray(sr / 2) { i ->
            val amp = if (i == sr / 4) 1.35f else 0.12f
            (amp * sin(2.0 * PI * 330.0 * i / sr)).toFloat()
        }
        val mastered = KokoroAudioPostProcessor.masterSpeechAudio(wave)
        assertEquals(wave.size, mastered.size)
        assertTrue(mastered.all { it.isFinite() && it in -0.98f..0.98f })

        val up = KokoroAudioPostProcessor.upsampleCubic(mastered, sr, 48_000)
        assertEquals(mastered.size * 2, up.size)
        assertTrue(up.all { it.isFinite() && it in -0.99f..0.99f })

        val dir = Files.createTempDirectory("vydra_wav_atomic").toFile()
        try {
            val outWav = File(dir, "mastered.wav")
            KokoroAudioPostProcessor.writeMonoPcm16Wav(up, 48_000, outWav)
            assertTrue(outWav.isFile && outWav.length() > 44L)
            assertFalse("Temporary .tmp file must not remain", File(dir, "mastered.wav.tmp").exists())
            val decoded = WavParser.decodeToStereoFloat(outWav.readBytes())
            assertNotNull(decoded)
            assertEquals(48_000, decoded!!.first)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun writeTarBz2(outFile: File, entries: List<Pair<String, ByteArray>>) {
        val baos = ByteArrayOutputStream()
        TarArchiveOutputStream(baos).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for ((name, bytes) in entries) {
                val entry = TarArchiveEntry(name)
                entry.size = bytes.size.toLong()
                tar.putArchiveEntry(entry)
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
        FileOutputStream(outFile).use { fos ->
            BZip2CompressorOutputStream(fos).use { bz ->
                bz.write(baos.toByteArray())
            }
        }
    }
}
