package io.github.artcraftandroid.filmcraft.core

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
        val tmpDir = kotlin.io.path.createTempDirectory("filmcraft-test").toFile()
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
        val s = MobileSession()
        s.newProject("TrimTest", 1080u, 1920u, 30u)
        val c = s.addBlank()
        val delta = s.trim(c, head = false, delta = -TPS)
        assertEquals(-TPS, delta)
        assertEquals(3 * TPS, s.timeline().duration)

        val audio = s.previewSpeech(SpeechSettings("Hello FilmCraft", "basic-female", 1.0, 0))
        assertEquals(24_000u, audio.sampleRate)
        assertTrue(audio.pcm.isNotEmpty())
        assertNull(s.undo()?.let { null }) // verify undo exists without throwing
    }
}
