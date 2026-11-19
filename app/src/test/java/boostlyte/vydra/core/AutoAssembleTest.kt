package boostlyte.vydra.core

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoAssembleTest {

    private fun buildWordTranscript(sceneTexts: List<String>, startOffsetSec: Double = 0.2): TranscriptData {
        val segments = mutableListOf<TranscriptSegment>()
        var cursorSec = startOffsetSec
        for (text in sceneTexts) {
            val words = mutableListOf<TranscriptWord>()
            val segStart = cursorSec
            val tokens = text.split(Regex("\\s+")).filter { it.isNotBlank() }
            for (tok in tokens) {
                val wStart = cursorSec
                val wEnd = wStart + 0.32
                words += TranscriptWord(tok, wStart, wEnd)
                cursorSec = wEnd + 0.06
            }
            val segEnd = (cursorSec - 0.06).coerceAtLeast(segStart + 0.2)
            segments += TranscriptSegment(segStart, segEnd, text, words)
            cursorSec += 0.25
        }
        return TranscriptData(
            language = "en",
            fullTranscript = sceneTexts.joinToString(" "),
            audioDurationSeconds = cursorSec + 0.4,
            segments = segments,
        )
    }

    private fun setupStoreWithImagesAndCaptions(
        imageNames: List<String>,
        transcript: TranscriptData?,
    ): ProjectStore {
        val store = ProjectStore()
        val snap = store.snapshot
        val audioId = snap.allocId()
        val totalAudioTicks = ((transcript?.audioDurationSeconds ?: 10.0) * TPS).toLong()
        snap.items[audioId] = MediaItemRecord(
            id = audioId,
            name = "Voiceover 1.wav",
            kind = ClipKind.AUDIO,
            path = "/tmp/voiceover_1.wav",
            durationTicks = totalAudioTicks,
            hasAudio = true,
        )
        snap.audioLanes[0].clips += ClipRecord(
            id = snap.allocId(),
            itemId = audioId,
            kind = ClipKind.AUDIO,
            start = 0L,
            duration = totalAudioTicks,
            name = "Voiceover 1.wav",
        )
        for (name in imageNames) {
            val itemId = snap.allocId()
            snap.items[itemId] = MediaItemRecord(
                id = itemId,
                name = name,
                kind = ClipKind.IMAGE,
                path = "/tmp/$name",
                durationTicks = 4L * TPS,
                width = 1920,
                height = 1080,
            )
        }
        if (transcript != null) {
            val ct = CaptionTrackRecord(
                id = snap.allocId(),
                captions = SpeechAndCaptions.buildCaptionRecordsFromTranscript(transcript, snap).toMutableList(),
                transcript = transcript,
            )
            snap.captionTrack = ct
        }
        return store
    }

    @Test
    fun parseSceneMapValidatesAndParsesSixtyFiveMultilineScenes() {
        val sb = StringBuilder()
        for (i in 1..65) {
            sb.append("Scene ").append(i).append(": Line one of scene ").append(i).append(".\n")
            if (i % 5 == 0) {
                sb.append("Continuation paragraph for scene ").append(i).append(".\n")
            }
            sb.append('\n')
        }
        val parsed = AutoAssemble.parseSceneMap(sb.toString())
        assertTrue(parsed is SceneParseResult.Success)
        val scenes = (parsed as SceneParseResult.Success).scenes
        assertEquals(65, scenes.size)
        assertEquals(1, scenes.first().number)
        assertEquals(65, scenes.last().number)
        assertTrue(scenes[4].text.contains("Continuation paragraph for scene 5."))

        assertTrue(AutoAssemble.parseSceneMap("   ") is SceneParseResult.Error)
        assertTrue(AutoAssemble.parseSceneMap("Random line without header\nScene 1: Hello") is SceneParseResult.Error)
        assertTrue(AutoAssemble.parseSceneMap("Scene abc: Hello") is SceneParseResult.Error)
        assertTrue(AutoAssemble.parseSceneMap("Scene 0: Zero") is SceneParseResult.Error)
        assertTrue(AutoAssemble.parseSceneMap("Scene 1: First\nScene 1: Duplicate") is SceneParseResult.Error)
        assertTrue(AutoAssemble.parseSceneMap("Scene 1: First\nScene 2:   ") is SceneParseResult.Error)
    }

    @Test
    fun autoAssembleRequiresSavedCaptionsFirst() {
        val store = setupStoreWithImagesAndCaptions(listOf("01.jpg", "02.jpg"), transcript = null)
        val preview = AutoAssemble.previewAutoAssemble(store.snapshot, "Scene 1: Hello world\nScene 2: Second line")
        assertFalse(preview.hasCaptions)
        assertFalse(preview.canAssemble)

        var threw = false
        try {
            AutoAssemble.applyAutoAssemble(store, "Scene 1: Hello world")
        } catch (_: MobileException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun alignsSixtyFiveScenesAndHandlesSkippedSceneWithoutDrift() {
        val spokenTexts = (1..65).filter { it != 17 }.map { n ->
            "This is unique narration segment number $n explaining pattern recognition and software."
        }
        val transcript = buildWordTranscript(spokenTexts, startOffsetSec = 0.1)
        val store = setupStoreWithImagesAndCaptions(
            imageNames = (1..65).map { "scene_${it}.jpg" },
            transcript = transcript,
        )

        val sceneMap = (1..65).joinToString("\n") { n ->
            val apostrophe = if (n % 2 == 0) "it\u2019s" else "it is"
            "Scene $n: This is unique narration segment number $n explaining pattern recognition, $apostrophe software!"
        }

        val preview = AutoAssemble.previewAutoAssemble(store.snapshot, sceneMap)
        assertTrue(preview.hasCaptions)
        assertEquals(65, preview.scenesDetected)
        assertEquals(64, preview.scenesMatched)
        assertEquals(listOf(17), preview.unmatchedScenes)

        // Verify Scene 18 did not suffer cascading drift from skipped Scene 17
        val a18 = preview.assignments.first { it.scene.number == 18 }
        assertTrue(a18.matchedTiming.matched)
        val expected18Start = transcript.segments[16].startSec // 17th spoken segment = Scene 18
        assertTrue(abs(a18.matchedTiming.startSec!! - expected18Start) < 0.15)
    }

    @Test
    fun imageMatchingPrioritizesSceneNumbersThenNaturalSortFallback() {
        val texts = listOf(
            "Alpha opening intro narration.",
            "Bravo middle demonstration clip.",
            "Charlie closing summary thoughts.",
        )
        val transcript = buildWordTranscript(texts)
        val snap = setupStoreWithImagesAndCaptions(
            imageNames = listOf("clip_10.png", "scene_3.jpg", "clip_2.png"),
            transcript = transcript,
        ).snapshot

        val preview = AutoAssemble.previewAutoAssemble(
            snap,
            "Scene 1: Alpha opening intro narration.\nScene 2: Bravo middle demonstration clip.\nScene 3: Charlie closing summary thoughts.",
        )
        assertEquals(3, preview.imagesMatched)
        // Natural sort picks clip_2.png before clip_10.png for Scenes 1 & 2, while explicit scene_3.jpg binds to Scene 3
        assertEquals("clip_2.png", preview.assignments[0].item?.name)
        assertEquals("clip_10.png", preview.assignments[1].item?.name)
        assertEquals("scene_3.jpg", preview.assignments[2].item?.name)
    }

    @Test
    fun assembledClipsLockAudioCaptionsUseCenteredTransitionsWithZeroDriftAndVariedKenBurns() {
        val texts = (1..12).map { i ->
            when (i) {
                1 -> "You hear artificial intelligence everywhere today, what is it really?"
                2 -> "At its core software learns patterns from millions of labeled examples."
                3 -> "Show a neural network enough photos of cats and it spots cats automatically."
                4 -> "No magic exists behind the curtain, just statistical optimization running fast."
                5 -> "Voice assistants already live inside your pocket unlocking phones every morning."
                6 -> "Navigation maps route daily traffic smoothly around crowded highway bottlenecks."
                7 -> "Predictive keyboards finish common sentences accurately while you type messages."
                8 -> "Every model predicts likely outcomes based strictly on prior training observations."
                9 -> "Doctors now review medical imaging scans faster alongside automated triage tools."
                10 -> "Musicians experiment with stem separation and clean audio restoration workflows."
                11 -> "Creators assemble visual documentaries cleanly synced directly to spoken narration."
                else -> "Start building your next story confidently using crisp paced visual scenes."
            }
        }
        val transcript = buildWordTranscript(texts, startOffsetSec = 0.0)
        val imageNames = (1..12).map { String.format("%02d_shot.jpg", it) }
        val store = setupStoreWithImagesAndCaptions(imageNames, transcript)

        val beforeAudio = store.snapshot.audioLanes[0].clips.map { it.copyDeep() }
        val beforeCaptions = store.snapshot.captionTrack!!.captions.map { it.copyDeep() }
        val expectedSceneStarts = transcript.segments.map { seg ->
            store.snapshot.snapNearest((seg.startSec * TPS).toLong())
        }

        val sceneMap = texts.mapIndexed { idx, txt -> "Scene ${idx + 1}: $txt" }.joinToString("\n")
        val res = AutoAssemble.applyAutoAssemble(
            store = store,
            sceneMapText = sceneMap,
            applyKenBurns = true,
            applyTransitions = true,
        )

        assertEquals(12, res.placedClips)
        assertEquals(12, res.matchedScenes)
        assertTrue(res.transitionsAdded > 0)

        val snap = store.snapshot
        // 1. Audio & Captions strictly untouched
        assertEquals(beforeAudio.map { it.start to it.duration }, snap.audioLanes[0].clips.map { it.start to it.duration })
        assertEquals(beforeCaptions.map { it.start to it.duration }, snap.captionTrack!!.captions.map { it.start to it.duration })

        val main = snap.videoLanes[0]
        assertEquals(12, main.clips.size)

        // 2. Non-repeating Ken Burns motion across consecutive clips
        for (i in main.clips.indices) {
            assertTrue(main.clips[i].motion.isNotEmpty())
            assertTrue(PresetsCatalog.findKenBurns(main.clips[i].motion) != null)
            if (i > 0) {
                assertNotEquals(main.clips[i - 1].motion, main.clips[i].motion)
            }
        }

        // 3. Transitions centered on scene boundaries without cumulative rippleMain drift
        for (i in 1 until main.clips.size) {
            val prev = main.clips[i - 1]
            val cur = main.clips[i]
            val tr = main.transitions.firstOrNull { it.from == prev.id && it.to == cur.id }
            val expectedCut = snap.snap(expectedSceneStarts[i])
            if (tr != null) {
                val midpoint = tr.start + tr.duration / 2L
                assertTrue(abs(midpoint - expectedCut) <= snap.frameDuration())
            } else {
                assertTrue(abs(cur.start - expectedCut) <= snap.frameDuration())
            }
        }

        // Running rippleMain again produces identical starts (0 cumulative drift)
        val startsBeforeRipple = main.clips.map { it.start to it.duration }
        TimelineEdits.rippleMain(snap)
        val startsAfterRipple = main.clips.map { it.start to it.duration }
        assertEquals(startsBeforeRipple, startsAfterRipple)
    }

    @Test
    fun kenBurnsTransformCoversOutputFrameWithZeroBlackBorders() {
        val outW = 1080f
        val outH = 1920f
        val bw = 1080f
        val bh = 720f // landscape photo inside portrait frame
        for (spec in PresetsCatalog.KEN_BURNS) {
            for (step in 0..10) {
                val p = step / 10f
                val t = PresetsCatalog.computeKenBurnsTransform(spec.id, p, bw, bh, outW, outH, userScale = 1f)
                val drawnW = bw * t.scale
                val drawnH = bh * t.scale
                val left = (outW - drawnW) / 2f + t.panX
                val right = left + drawnW
                val top = (outH - drawnH) / 2f + t.panY
                val bottom = top + drawnH
                assertTrue("${spec.id} left edge exposed at p=$p", left <= 0.5f)
                assertTrue("${spec.id} right edge exposed at p=$p", right >= outW - 0.5f)
                assertTrue("${spec.id} top edge exposed at p=$p", top <= 0.5f)
                assertTrue("${spec.id} bottom edge exposed at p=$p", bottom >= outH - 0.5f)
            }
        }
    }

    @Test
    fun snapshotSerializationPreservesTranscriptAndMotion() {
        val texts = listOf("Hello Vydra creators.", "Welcome back to the timeline.")
        val transcript = buildWordTranscript(texts)
        val store = setupStoreWithImagesAndCaptions(listOf("scene_1.jpg", "scene_2.jpg"), transcript)
        AutoAssemble.applyAutoAssemble(
            store = store,
            sceneMapText = "Scene 1: Hello Vydra creators.\nScene 2: Welcome back to the timeline.",
            applyKenBurns = true,
            applyTransitions = true,
        )
        val json = ProjectStore.serializeSnapshot(store.snapshot)
        val restored = ProjectStore.deserializeSnapshot(json)
        assertNotEquals(null, restored.captionTrack?.transcript)
        assertEquals(
            store.snapshot.captionTrack!!.transcript!!.allWords().size,
            restored.captionTrack!!.transcript!!.allWords().size,
        )
        assertEquals(
            store.snapshot.videoLanes[0].clips.map { it.motion },
            restored.videoLanes[0].clips.map { it.motion },
        )
    }
}
