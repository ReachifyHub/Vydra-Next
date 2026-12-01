package boostlyte.vydra.core

import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CreatorAutomationTest {

    private fun writeSyntheticVoiceWav(
        file: File,
        sampleRate: Int = 24_000,
        totalSeconds: Double = 3.2,
        activeRangesSec: List<ClosedFloatingPointRange<Double>>,
    ) {
        val totalFrames = (sampleRate * totalSeconds).toInt()
        val pcm = FloatArray(totalFrames) { idx ->
            val t = idx.toDouble() / sampleRate.toDouble()
            val speaking = activeRangesSec.any { t in it }
            if (speaking) (0.35 * sin(2.0 * PI * 240.0 * t)).toFloat() else 0f
        }
        KokoroAudioPostProcessor.writeMonoPcm16Wav(pcm, sampleRate, file)
    }

    @Test
    fun buildDuckKeyframesMergesCloseCuesAndRampsSmoothly() {
        val kfs = AudioAutomation.buildDuckKeyframes(
            baseVolume = 1.0,
            duckRatio = 0.25,
            clipStart = 0L,
            clipDuration = 10L * TPS,
            speechRegionsTimelineTicks = listOf(
                1L * TPS to 2L * TPS,
                (2.2 * TPS).toLong() to 4L * TPS, // gap < attack + release -> merged!
                7L * TPS to 8L * TPS,
            ),
        )
        assertTrue(kfs.size >= 6)
        assertEquals(1.0, TimelineEdits.effectiveVolumeAt(1.0, kfs, 0L), 0.01)
        assertEquals(0.25, TimelineEdits.effectiveVolumeAt(1.0, kfs, (1.5 * TPS).toLong()), 0.02)
        // Merged gap at 2.1s stays ducked instead of pumping up and back down
        assertEquals(0.25, TimelineEdits.effectiveVolumeAt(1.0, kfs, (2.1 * TPS).toLong()), 0.02)
        // Recovers to full volume at 5.5s between speech blocks
        assertEquals(1.0, TimelineEdits.effectiveVolumeAt(1.0, kfs, (5.5 * TPS).toLong()), 0.02)
        // Ducked again during second speech block
        assertEquals(0.25, TimelineEdits.effectiveVolumeAt(1.0, kfs, (7.5 * TPS).toLong()), 0.02)
    }

    @Test
    fun autoDuckClipDucksMusicUnderCaptionsAndRestoresOnUndo() {
        val tmpDir = Files.createTempDirectory("vydra_duck_test").toFile()
        try {
            val musicWav = File(tmpDir, "bgm.wav")
            writeSyntheticVoiceWav(musicWav, totalSeconds = 8.0, activeRangesSec = listOf(0.0..8.0))

            val store = ProjectStore()
            store.snapshot = store.newEmpty("DuckProject", 1080, 1920, 30)
            val snap = store.snapshot
            val musicItemId = snap.allocId()
            snap.items[musicItemId] = MediaItemRecord(
                id = musicItemId,
                name = "BGM.wav",
                kind = ClipKind.AUDIO,
                path = musicWav.absolutePath,
                durationTicks = 8L * TPS,
                hasAudio = true,
            )
            val musicClipId = snap.allocId()
            snap.audioLanes[0].clips += ClipRecord(
                id = musicClipId,
                itemId = musicItemId,
                kind = ClipKind.AUDIO,
                start = 0L,
                duration = 8L * TPS,
                volume = 0.8,
                name = "BGM.wav",
            )
            val ct = CaptionTrackRecord(id = snap.allocId())
            ct.captions += CaptionRecord(id = snap.allocId(), start = 1L * TPS, duration = 2L * TPS, text = "Hello creators")
            ct.captions += CaptionRecord(id = snap.allocId(), start = 5L * TPS, duration = 2L * TPS, text = "Watch this edit")
            snap.captionTrack = ct

            val res = AudioAutomation.autoDuckClip(store, musicClipId, DuckPreset.BALANCED.ratio)
            assertEquals(2, res.duckedSegments)
            assertEquals(0.2, res.minVolume, 0.01)

            val updatedClip = TimelineEdits.findClipOrThrow(store.snapshot, musicClipId).clip
            assertTrue(updatedClip.volumeKeyframes.isNotEmpty())
            assertEquals(0.2, TimelineEdits.effectiveVolumeAt(updatedClip.volume, updatedClip.volumeKeyframes, 2L * TPS), 0.02)
            assertEquals(0.8, TimelineEdits.effectiveVolumeAt(updatedClip.volume, updatedClip.volumeKeyframes, 4L * TPS), 0.02)

            assertNotNull(store.undo())
            val undone = TimelineEdits.findClipOrThrow(store.snapshot, musicClipId).clip
            assertTrue(undone.volumeKeyframes.isEmpty())
            assertEquals(0.8, undone.volume, 0.01)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun silenceAnalysisAndJumpCutTrimPauseKeepCaptionsAlignedAndUndoCleanly() {
        val tmpDir = Files.createTempDirectory("vydra_silence_test").toFile()
        try {
            val voWav = File(tmpDir, "vo.wav")
            // Speech 0..1.0s, silent pause 1.0..2.2s, speech 2.2..3.2s
            writeSyntheticVoiceWav(
                voWav,
                totalSeconds = 3.2,
                activeRangesSec = listOf(0.05..0.95, 2.25..3.15),
            )

            val store = ProjectStore()
            store.snapshot = store.newEmpty("SilenceProject", 1080, 1920, 30)
            val snap = store.snapshot
            val voItemId = snap.allocId()
            snap.items[voItemId] = MediaItemRecord(
                id = voItemId,
                name = "Voiceover 1",
                kind = ClipKind.AUDIO,
                path = voWav.absolutePath,
                durationTicks = (3.2 * TPS).toLong(),
                hasAudio = true,
            )
            val voClipId = snap.allocId()
            snap.audioLanes[0].clips += ClipRecord(
                id = voClipId,
                itemId = voItemId,
                kind = ClipKind.AUDIO,
                start = 0L,
                duration = (3.2 * TPS).toLong(),
                name = "Voiceover 1",
            )
            val ct = CaptionTrackRecord(id = snap.allocId())
            ct.captions += CaptionRecord(id = snap.allocId(), start = (0.1 * TPS).toLong(), duration = (0.8 * TPS).toLong(), text = "Part one")
            ct.captions += CaptionRecord(id = snap.allocId(), start = (2.3 * TPS).toLong(), duration = (0.8 * TPS).toLong(), text = "Part two")
            snap.captionTrack = ct

            val analysis = AudioAutomation.analyzeSilence(store, voClipId, SilencePreset.BALANCED)
            assertEquals(1, analysis.pauseCount)
            assertTrue("Expected >= 0.8s saved, got ${analysis.savedTicks.toDouble() / TPS}", analysis.savedTicks >= (0.8 * TPS).toLong())
            assertEquals(2, analysis.keepRegionsTicks.size)

            val cut = AudioAutomation.applySilenceRemoval(store, voClipId, SilencePreset.BALANCED)
            assertEquals(2, cut.keptSegments)
            assertEquals(1, cut.pausesRemoved)

            val clipsAfter = store.snapshot.audioLanes[0].clips
            assertEquals(2, clipsAfter.size)
            assertEquals(0L, clipsAfter[0].start)
            assertEquals(clipsAfter[0].end, clipsAfter[1].start)

            val capsAfter = store.snapshot.captionTrack!!.captions
            assertEquals(2, capsAfter.size)
            // Second caption shifted earlier alongside its kept speech clip
            assertTrue("Expected shifted caption < 2.0s, got ${capsAfter[1].start.toDouble() / TPS}", capsAfter[1].start < (2.0 * TPS).toLong())

            assertNotNull(store.undo())
            assertEquals(1, store.snapshot.audioLanes[0].clips.size)
            assertEquals((3.2 * TPS).toLong(), store.snapshot.audioLanes[0].clips[0].duration)
            assertEquals((2.3 * TPS).toLong(), store.snapshot.captionTrack!!.captions[1].start)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun retentionPacingAppliesBatchMotionTransitionsAndPunchZoomWithUndo() {
        val store = ProjectStore()
        store.snapshot = store.newEmpty("PacingProject", 1080, 1920, 30)
        val snap = store.snapshot
        val main = snap.videoLanes.first()

        val clipIds = mutableListOf<Long>()
        var cursor = 0L
        for (i in 1..3) {
            val itemId = snap.allocId()
            snap.items[itemId] = MediaItemRecord(
                id = itemId,
                name = "Scene $i.jpg",
                kind = ClipKind.IMAGE,
                path = "/tmp/scene_$i.jpg",
                durationTicks = 10L * TPS,
                width = 1920,
                height = 1080,
            )
            val cid = snap.allocId()
            clipIds += cid
            main.clips += ClipRecord(
                id = cid,
                itemId = itemId,
                kind = ClipKind.IMAGE,
                start = cursor,
                duration = 10L * TPS,
                name = "Scene $i.jpg",
            )
            cursor += 10L * TPS
        }
        val ct = CaptionTrackRecord(id = snap.allocId())
        ct.captions += CaptionRecord(id = snap.allocId(), start = 11L * TPS, duration = 2L * TPS, text = "Second scene")
        snap.captionTrack = ct

        // 1. Batch varied Ken Burns motion
        val motionCount = RetentionPacing.applyBatchKenBurnsMain(store, clear = false)
        assertEquals(3, motionCount)
        val motions = store.snapshot.videoLanes.first().clips.map { it.motion }
        assertTrue(motions.all { it.isNotEmpty() })
        assertFalse(motions[0] == motions[1])

        // 2. Batch seamless transitions
        val trRes = RetentionPacing.applyBatchTransitionsMain(store, clear = false, durationSec = 0.35)
        assertEquals(2, trRes.transitionsCount)
        assertEquals(2, store.snapshot.videoLanes.first().transitions.size)

        // 3. Timed retention punch-in zoom
        val kfCount = RetentionPacing.applyRetentionPunchZoom(
            store = store,
            targetClipId = clipIds[0],
            intervalSec = 3.0,
            zoomScale = 1.12,
            syncToBeats = false,
            clear = false,
        )
        assertTrue(kfCount >= 4)
        val punched = TimelineEdits.findClipOrThrow(store.snapshot, clipIds[0]).clip
        val scales = punched.visualKeyframes.map { it.scale }.distinct()
        assertTrue(scales.any { abs(it - 1.0) < 0.01 })
        assertTrue(scales.any { abs(it - 1.12) < 0.01 })

        // 4. Beat-synced retention punch-in zoom
        val audioItemId = snap.allocId()
        snap.items[audioItemId] = MediaItemRecord(
            id = audioItemId,
            name = "BeatTrack.wav",
            kind = ClipKind.AUDIO,
            path = "/tmp/beats.wav",
            durationTicks = 10L * TPS,
            hasAudio = true,
        )
        store.snapshot.audioLanes[0].clips += ClipRecord(
            id = snap.allocId(),
            itemId = audioItemId,
            kind = ClipKind.AUDIO,
            start = 0L,
            duration = 10L * TPS,
            beatMarkers = mutableListOf(2L * TPS, 5L * TPS),
            name = "BeatTrack.wav",
        )
        val beatKfCount = RetentionPacing.applyRetentionPunchZoom(
            store = store,
            targetClipId = clipIds[0],
            intervalSec = 3.0,
            zoomScale = 1.18,
            syncToBeats = true,
            clear = false,
        )
        assertTrue(beatKfCount >= 4)
        val beatClip = TimelineEdits.findClipOrThrow(store.snapshot, clipIds[0]).clip
        assertTrue(beatClip.visualKeyframes.any { abs(it.scale - 1.18) < 0.01 })

        // Clear + undo verification
        RetentionPacing.applyBatchKenBurnsMain(store, clear = true)
        assertTrue(store.snapshot.videoLanes.first().clips.all { it.motion.isEmpty() })
        assertNotNull(store.undo())
        assertTrue(store.snapshot.videoLanes.first().clips.all { it.motion.isNotEmpty() })
    }
}
