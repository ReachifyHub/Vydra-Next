package boostlyte.vydra.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Base64
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhisperFeatureAndModelsTest {

    @Test
    fun speechModelsTrackDiskStateAccurately() {
        val prevRoot = SpeechRuntime.dataRootDir
        val tempRoot = Files.createTempDirectory("vydra_models_test").toFile()
        try {
            SpeechRuntime.dataRootDir = tempRoot.absolutePath
            val initial = speechModels()
            assertEquals(listOf("whisper-base", "whisper-small"), initial.map { it.id })
            for (m in initial) {
                assertFalse("${m.id} should not be installed initially", m.installed)
                assertTrue("${m.id} size should be > 0", m.size > 0uL)
                assertEquals(m.size, m.missing)
                assertEquals(3, m.files.size)
            }

            // Simulate exact downloaded base model files on disk
            val base = initial.first { it.id == "whisper-base" }
            val baseDir = File(base.dir).apply { mkdirs() }
            for (f in base.files) {
                RandomAccessFile(File(baseDir, f.name), "rw").use { raf ->
                    raf.setLength(f.size.toLong())
                }
            }
            val afterBase = speechModels().associateBy { it.id }
            assertTrue(afterBase.getValue("whisper-base").installed)
            assertEquals(0uL, afterBase.getValue("whisper-base").missing)
            assertFalse(afterBase.getValue("whisper-small").installed)
            assertTrue(afterBase.getValue("whisper-small").missing > 0uL)

            // Corrupt/partial single file drops installed back to false
            File(baseDir, base.files.first().name).writeBytes(ByteArray(128))
            val partialBase = speechModels().first { it.id == "whisper-base" }
            assertFalse(partialBase.installed)
            assertEquals(base.files.first().size, partialBase.missing)
        } finally {
            SpeechRuntime.dataRootDir = prevRoot
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun parseConfigUsesCorrectDefaultsForBaseAndSmall() {
        val baseCfg = WhisperEngine.parseConfig(emptyMap(), "whisper-base")
        assertEquals(6, baseCfg.nTextLayer)
        assertEquals(512, baseCfg.nTextState)

        val smallCfg = WhisperEngine.parseConfig(emptyMap(), "whisper-small")
        assertEquals(12, smallCfg.nTextLayer)
        assertEquals(768, smallCfg.nTextState)
    }

    @Test
    fun slaneyMelFiltersAndLogMelShapeAreValid() {
        val filters = WhisperFeatureExtractor.buildSlaneyMelFilters(80)
        assertEquals(80 * 201, filters.size)
        for (m in 0 until 80) {
            var rowSum = 0.0
            for (k in 0 until 201) {
                val w = filters[m * 201 + k]
                assertTrue("Filter weight must be >= 0", w >= 0f)
                rowSum += w
            }
            assertTrue("Mel band $m must have positive area", rowSum > 0.0)
        }

        // 1 second of 440 Hz tone at 48kHz stereo -> 16kHz mono -> [80, 3000] mel
        val srcRate = 48_000
        val stereo = FloatArray(srcRate * 2)
        for (i in 0 until srcRate) {
            val s = (0.3 * sin(2.0 * PI * 440.0 * i / srcRate)).toFloat()
            stereo[i * 2] = s
            stereo[i * 2 + 1] = s
        }
        val mono16k = WhisperFeatureExtractor.stereoToMono16k(stereo, srcRate, srcRate)
        assertEquals(16_000, mono16k.size)

        val mel = WhisperFeatureExtractor.computeLogMel(mono16k, 80)
        assertEquals(80 * 3000, mel.size)
        for (v in mel) {
            assertFalse("Mel value should not be NaN", v.isNaN())
            assertFalse("Mel value should not be Infinite", v.isInfinite())
        }
    }

    @Test
    fun vocabDecodesSplitUtf8AndTimestampSegments() {
        val tokFile = Files.createTempFile("whisper_tokens", ".txt").toFile()
        try {
            val enc = Base64.getEncoder()
            val helloBytes = " Hello".toByteArray(Charsets.UTF_8)
            val worldBytes = " world!".toByteArray(Charsets.UTF_8)
            // Split multi-byte UTF-8 emoji across two tokens
            val emojiBytes = " 😀".toByteArray(Charsets.UTF_8)
            val emojiPart1 = emojiBytes.copyOfRange(0, 3)
            val emojiPart2 = emojiBytes.copyOfRange(3, emojiBytes.size)
            val musicBytes = "[Music]".toByteArray(Charsets.UTF_8)

            tokFile.writeText(
                listOf(
                    "${enc.encodeToString(helloBytes)} 10",
                    "${enc.encodeToString(worldBytes)} 11",
                    "${enc.encodeToString(emojiPart1)} 12",
                    "${enc.encodeToString(emojiPart2)} 13",
                    "${enc.encodeToString(musicBytes)} 14",
                ).joinToString("\n"),
            )

            val vocab = WhisperVocab.load(tokFile)
            assertEquals(" Hello world! 😀", vocab.decodeBytes(listOf(10, 11, 12, 13)))

            val tokens = listOf(
                50364,       // <|0.00|>
                10, 11,      // " Hello world!"
                50464,       // <|2.00|>
                50489,       // <|2.50|>
                14,          // "[Music]" -> filtered as non-speech annotation
                50564,       // <|4.00|>
                50257,       // <|endoftext|>
            )
            val segs = WhisperTimestampParser.parseSegments(
                tokens = tokens,
                timestampBegin = 50364,
                eot = 50257,
                vocab = vocab,
                maxWindowSec = 10.0,
            )
            assertEquals(1, segs.size)
            assertEquals(0.0, segs[0].startSec, 1e-6)
            assertEquals(2.0, segs[0].endSec, 1e-6)
            assertEquals("Hello world!", segs[0].text)
        } finally {
            tokFile.delete()
        }
    }

    @Test
    fun buildCaptionRecordsSplitsLongSegmentsUsingExactWordTimestamps() {
        val snap = ProjectSnapshot()
        val words = (0 until 12).map { idx ->
            val start = 0.5 + idx * 0.4
            TranscriptWord("word$idx" + if (idx == 5) "." else "", start, start + 0.35)
        }
        val transcript = TranscriptData(
            language = "en",
            fullTranscript = words.joinToString(" ") { it.word },
            audioDurationSeconds = 6.0,
            segments = listOf(
                TranscriptSegment(0.5, 5.25, words.joinToString(" ") { it.word }, words),
            ),
        )
        val captions = SpeechAndCaptions.buildCaptionRecordsFromTranscript(transcript, snap)
        assertEquals(2, captions.size)
        assertEquals("word0 word1 word2 word3 word4 word5.", captions[0].text)
        assertEquals("word6 word7 word8 word9 word10 word11", captions[1].text)
        assertTrue(captions[0].end <= captions[1].start)
    }

    @Test
    fun promptTokenSequenceSupportsAutoDetectExplicitAndMonolingual() {
        val langMap = mapOf("en" to 50259, "es" to 50262, "fr" to 50265)
        val multiCfg = WhisperEngine.Config(
            nMels = 80,
            nAudioCtx = 1500,
            nTextLayer = 4,
            nTextCtx = 448,
            nTextState = 384,
            sot = 50258,
            eot = 50257,
            translate = 50358,
            transcribe = 50359,
            noTimestamps = 50363,
            noSpeech = 50362,
            isMultilingual = true,
            langToId = langMap,
            sotSequence = listOf(50258, 50259, 50359),
        )
        val sotLogits = FloatArray(51000) { -10f }.apply {
            this[50265] = 8.5f // strong French signal
            this[50259] = 2.0f
        }
        // Auto-detect selects French then transcribe
        assertEquals(
            listOf(50265, 50359),
            WhisperEngine.buildRemainingPromptTokens(multiCfg, "auto", sotLogits),
        )
        // Explicit Spanish overrides logits
        assertEquals(
            listOf(50262, 50359),
            WhisperEngine.buildRemainingPromptTokens(multiCfg, "es", sotLogits),
        )
        // Monolingual model only sends transcribe after SOT
        val monoCfg = multiCfg.copy(isMultilingual = false)
        assertEquals(
            listOf(50359),
            WhisperEngine.buildRemainingPromptTokens(monoCfg, "auto", sotLogits),
        )
    }

    @Test
    fun prepareTimelineAudioForCaptionsSupportsDirectM4aAndContentUrisAndRejectsEmptyTimeline() {
        val dir = Files.createTempDirectory("vydra_prep_caption_audio").toFile()
        try {
            val outWav = File(dir, "mixed.wav")

            // 1. Empty timeline fails cleanly
            val emptyStore = ProjectStore()
            var emptyErr: String? = null
            try {
                SpeechAndCaptions.prepareTimelineAudioForCaptions(emptyStore, "proj-empty", outWav)
            } catch (ex: MobileException) {
                emptyErr = ex.message
            }
            assertEquals("Add voiceover or audio to the timeline first.", emptyErr)

            // 2. Single unedited M4A file uses fast-path without rewriting to WAV
            val m4aFile = File(dir, "voice.m4a").apply {
                writeBytes(byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 0, 0, 0, 0))
            }
            val fileStore = ProjectStore()
            val fileSnap = fileStore.snapshot
            val fileItemId = fileSnap.allocId()
            fileSnap.items[fileItemId] = MediaItemRecord(
                id = fileItemId,
                name = "voice.m4a",
                kind = ClipKind.AUDIO,
                path = m4aFile.absolutePath,
                durationTicks = 5L * TPS,
                hasAudio = true,
            )
            fileSnap.audioLanes[0].clips += ClipRecord(
                id = fileSnap.allocId(),
                itemId = fileItemId,
                kind = ClipKind.AUDIO,
                start = 0L,
                duration = 5L * TPS,
                name = "voice.m4a",
            )
            val preparedFile = SpeechAndCaptions.prepareTimelineAudioForCaptions(fileStore, "proj-m4a", outWav)
            assertEquals(m4aFile.absolutePath, preparedFile.uploadPathOrUri)
            assertFalse(preparedFile.shouldDeleteUploadFile)
            assertEquals(fileItemId.toString(), preparedFile.audioAssetId)
            assertEquals(5.0, preparedFile.durationSeconds, 1e-3)

            // 3. Single unedited content:// audio clip forwards content URI directly
            val uriStore = ProjectStore()
            val uriSnap = uriStore.snapshot
            val uriItemId = uriSnap.allocId()
            uriSnap.items[uriItemId] = MediaItemRecord(
                id = uriItemId,
                name = "VoiceNote",
                kind = ClipKind.AUDIO,
                path = "content://com.android.providers.media.documents/document/audio%3A99",
                durationTicks = 8L * TPS,
                hasAudio = true,
            )
            uriSnap.audioLanes[0].clips += ClipRecord(
                id = uriSnap.allocId(),
                itemId = uriItemId,
                kind = ClipKind.AUDIO,
                start = 0L,
                duration = 8L * TPS,
                name = "VoiceNote",
            )
            val preparedUri = SpeechAndCaptions.prepareTimelineAudioForCaptions(uriStore, "proj-uri", outWav)
            assertEquals("content://com.android.providers.media.documents/document/audio%3A99", preparedUri.uploadPathOrUri)
            assertFalse(preparedUri.shouldDeleteUploadFile)
            assertEquals(uriItemId.toString(), preparedUri.audioAssetId)
            assertEquals(8.0, preparedUri.durationSeconds, 1e-3)
        } finally {
            dir.deleteRecursively()
        }
    }
}
