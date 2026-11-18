package boostlyte.vydra.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileSessionTest {
    @Test
    fun newProjectRippleSplitTransitionAndUndoRedoWork() {
        val tmpDir = kotlin.io.path.createTempDirectory("vydra-test").toFile()
        try {
            val s = MobileSession()
            s.start(tmpDir.absolutePath)
            val init = s.newProject("Test", 1080u, 1920u, 30u)
            assertEquals(1080u, init.width)
            assertEquals(1920u, init.height)
            assertEquals(0L, init.duration)

            val clip1 = s.addBlank()
            val clip2 = s.addBlank()
            var tl = s.timeline()
            val main = tl.lanes.first { it.kind == LaneKind.MAIN }
            assertEquals(2, main.clips.size)
            assertEquals(8 * TPS, tl.duration)

            // Apply transition between clip1 and clip2 — overlaps main track by transition duration
            val trId = s.setTransition(clip1, clip2, "dissolve", 0.5, all = false)
            assertNotNull(trId)
            tl = s.timeline()
            assertEquals(1, tl.transitions.size)
            assertTrue(tl.duration < 8 * TPS)

            // Split clip1 near middle
            s.setPlayhead(2 * TPS)
            val rightId = s.split(clip1)
            assertTrue(rightId != clip1)
            tl = s.timeline()
            assertEquals(3, tl.lanes.first { it.kind == LaneKind.MAIN }.clips.size)

            // Undo & Redo
            assertNotNull(s.undo())
            assertEquals(2, s.timeline().lanes.first { it.kind == LaneKind.MAIN }.clips.size)
            assertNotNull(s.redo())
            assertEquals(3, s.timeline().lanes.first { it.kind == LaneKind.MAIN }.clips.size)

            // Filter, Effect, Aspect Ratio, Export Plan
            s.setFilter(clip1, "cinematic", 120.0, merge = false, all = false)
            s.setEffect(clip1, "dreamy", 60.0, merge = false, all = false)
            val wide = s.setAspect(16u, 9u)
            assertEquals(1920u, wide.width)
            assertEquals(1080u, wide.height)

            val plan = s.exportPlan(ExportSettings(1080u, 30u, ExportQuality.MEDIUM))
            assertEquals(1920u, plan.width)
            assertEquals(1080u, plan.height)
            assertTrue(plan.estimatedBytes > 0uL)
            assertTrue(s.poll().dirty)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun trimAndSpeechMetadataWorkOffline() {
        val tmpDir = kotlin.io.path.createTempDirectory("vydra-speech-test").toFile()
        try {
            val s = MobileSession()
            s.start(tmpDir.absolutePath)
            s.newProject("TrimTest", 1080u, 1920u, 30u)
            val c = s.addBlank()
            val delta = s.trim(c, head = false, delta = -TPS)
            assertEquals(-TPS, delta)
            assertEquals(3 * TPS, s.timeline().duration)

            val wav = File(tmpDir, "speech.wav")
            val sampleRate = 24_000
            val frames = sampleRate / 2
            val dataSize = frames * 2
            val bb = java.nio.ByteBuffer.allocate(44 + dataSize).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVE".toByteArray()).put("fmt ".toByteArray())
            bb.putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
            bb.put("data".toByteArray()).putInt(dataSize)
            for (i in 0 until frames) bb.putShort(((i % 80) * 120).toShort())
            wav.writeBytes(bb.array())

            val settings = SpeechSettings("Hello Vydra", "af_heart", 1.0, 0)
            val speechId = s.addSpeechFile(wav.absolutePath, settings)
            assertEquals(settings, s.speechSettings(speechId))
            val updated = SpeechSettings("Updated Vydra", "am_adam", 1.25, 1)
            s.editSpeechFile(speechId, wav.absolutePath, updated)
            assertEquals(updated, s.speechSettings(speechId))
            assertNotNull(s.undo())
            assertEquals(settings, s.speechSettings(speechId))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun addWavAudioAdvancesDurationAndSafeNamePreservesExtension() {
        val longName = "screen_recording_" + "x".repeat(90) + ".mp4"
        val safe = boostlyte.vydra.engine.Projects.safeName(longName)
        assertTrue(safe.length <= 80)
        assertTrue(safe.endsWith(".mp4"))

        val tmpDir = kotlin.io.path.createTempDirectory("vydra-audio-test").toFile()
        try {
            val wav = File(tmpDir, "tone.wav")
            val sampleRate = 48_000
            val frames = sampleRate // 1 second
            val dataSize = frames * 2
            val bb = java.nio.ByteBuffer.allocate(44 + dataSize).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVE".toByteArray()).put("fmt ".toByteArray())
            bb.putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
            bb.put("data".toByteArray()).putInt(dataSize)
            for (i in 0 until frames) bb.putShort(((i % 100) * 100).toShort())
            wav.writeBytes(bb.array())

            val s = MobileSession()
            s.start(tmpDir.absolutePath)
            s.newProject("AudioOnly", 1080u, 1920u, 30u)
            val ids = s.addAudio(listOf(wav.absolutePath))
            assertEquals(1, ids.size)
            val tl = s.timeline()
            assertTrue(tl.duration >= TPS - (TPS / 30))
            val r = s.renderer()
            val mixed = r.mix(0L, 1024u)
            assertEquals(1024 * 8, mixed.size)
            assertTrue(mixed.any { it.toInt() != 0 })
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
