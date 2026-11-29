package boostlyte.vydra.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Tier1ToolsTest {

    @Test
    fun audioDenoiserAttenuatesSteadyHissAndPreservesStrongSignal() {
        val sampleRate = 48_000
        val frames = 2_400 // 50 ms
        val noiseOnly = FloatArray(frames * 2)
        val speechSignal = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val hiss = if (i % 2 == 0) 0.008f else -0.008f
            noiseOnly[i * 2] = hiss
            noiseOnly[i * 2 + 1] = hiss
            val tone = (0.45f * sin(2.0 * PI * 440.0 * i / sampleRate)).toFloat()
            speechSignal[i * 2] = tone
            speechSignal[i * 2 + 1] = tone
        }

        val noiseBeforeRms = rmsTail(noiseOnly, frames / 2)
        AudioDenoiser.processInPlace(noiseOnly, frames, sampleRate, amount = 0.85)
        val noiseAfterRms = rmsTail(noiseOnly, frames / 2)
        assertTrue(
            "Expected steady low-level noise to be attenuated (before=$noiseBeforeRms, after=$noiseAfterRms)",
            noiseAfterRms < noiseBeforeRms * 0.45,
        )

        val peakBefore = speechSignal.maxOf { abs(it) }
        AudioDenoiser.processInPlace(speechSignal, frames, sampleRate, amount = 0.85)
        val peakAfter = speechSignal.maxOf { abs(it) }
        assertTrue(
            "Expected strong 440Hz signal peak to remain largely intact (before=$peakBefore, after=$peakAfter)",
            peakAfter > peakBefore * 0.85f,
        )
    }

    @Test
    fun clipAnimationsComputeExpectedInAndOutTransforms() {
        val clipDur = 2L * TPS
        val animDur = TPS / 2L

        // Fade In
        val fadeStart = PresetsCatalog.computeClipAnimation("fade", animDur, "", animDur, 0L, clipDur)
        assertEquals(0f, fadeStart.alpha, 0.01f)
        val fadeMid = PresetsCatalog.computeClipAnimation("fade", animDur, "", animDur, animDur / 2L, clipDur)
        assertTrue(fadeMid.alpha in 0.1f..0.99f)
        val body = PresetsCatalog.computeClipAnimation("fade", animDur, "fade", animDur, TPS, clipDur)
        assertEquals(1f, body.alpha, 0.001f)
        assertEquals(1f, body.scale, 0.001f)

        // Slide Left In & Out
        val slideIn0 = PresetsCatalog.computeClipAnimation("slide_left", animDur, "", animDur, 0L, clipDur)
        assertEquals(1f, slideIn0.offsetXFrac, 0.01f)
        val slideOutEnd = PresetsCatalog.computeClipAnimation("", animDur, "slide_left", animDur, clipDur, clipDur)
        assertEquals(-1f, slideOutEnd.offsetXFrac, 0.01f)

        // Zoom In & Zoom Out
        val zoomIn0 = PresetsCatalog.computeClipAnimation("zoom_in", animDur, "", animDur, 0L, clipDur)
        assertTrue(zoomIn0.scale < 0.5f)
        val zoomOutEnd = PresetsCatalog.computeClipAnimation("", animDur, "zoom_in", animDur, clipDur, clipDur)
        assertTrue(zoomOutEnd.scale > 1.3f)
        assertEquals(0f, zoomOutEnd.alpha, 0.01f)

        // Spin & Pop
        val spin0 = PresetsCatalog.computeClipAnimation("spin", animDur, "", animDur, 0L, clipDur)
        assertEquals(-180f, spin0.rotationDeg, 1f)
        val spinEnd = PresetsCatalog.computeClipAnimation("", animDur, "spin", animDur, clipDur, clipDur)
        assertEquals(180f, spinEnd.rotationDeg, 1f)
        val popPeak = PresetsCatalog.computeClipAnimation("pop", animDur, "", animDur, (animDur * 0.72).toLong(), clipDur)
        assertTrue(popPeak.scale > 1.0f)
    }

    @Test
    fun switchTrackMovesClipsBetweenMainAndOverlayAndCleansUpTransitions() {
        val store = ProjectStore()
        store.snapshot = store.newEmpty("TrackTest", 1080, 1920, 30)
        val snap = store.snapshot
        snap.items[1L] = MediaItemRecord(1L, "ClipA", ClipKind.IMAGE, width = 1080, height = 1920)
        snap.items[2L] = MediaItemRecord(2L, "ClipB", ClipKind.IMAGE, width = 1920, height = 1080)
        val c1 = ClipRecord(id = 10L, itemId = 1L, kind = ClipKind.IMAGE, start = 0L, duration = 2L * TPS, name = "ClipA")
        val c2 = ClipRecord(id = 11L, itemId = 2L, kind = ClipKind.IMAGE, start = 2L * TPS, duration = 2L * TPS, name = "ClipB")
        snap.videoLanes.first().clips.addAll(listOf(c1, c2))
        snap.videoLanes.first().transitions += TransitionRecord(12L, "dissolve", from = 10L, to = 11L, start = 0L, duration = TPS / 2L)
        TimelineEdits.rippleMain(snap)

        // Move c2 from main to overlay
        TimelineEdits.switchTrack(store, 11L)
        assertEquals(1, store.snapshot.videoLanes.first().clips.size)
        assertEquals(0, store.snapshot.videoLanes.first().transitions.size)
        assertEquals(2, store.snapshot.videoLanes.size)
        assertEquals(listOf(11L), store.snapshot.videoLanes[1].clips.map { it.id })

        // Move c2 back to main; empty overlay lane should be removed and placement reset
        val moved = TimelineEdits.findClipOrThrow(store.snapshot, 11L).clip
        moved.posX = 200.0
        moved.posY = 300.0
        moved.scale = 0.5
        moved.rotation = 45.0
        TimelineEdits.switchTrack(store, 11L)

        assertEquals(1, store.snapshot.videoLanes.size)
        assertEquals(2, store.snapshot.videoLanes.first().clips.size)
        val backOnMain = TimelineEdits.findClipOrThrow(store.snapshot, 11L).clip
        assertEquals(null, backOnMain.posX)
        assertEquals(null, backOnMain.posY)
        assertEquals(1.0, backOnMain.scale, 0.001)
        assertEquals(0.0, backOnMain.rotation, 0.001)
    }

    @Test
    fun setCropUpdatesBaseClipBoxDimensions() {
        val store = ProjectStore()
        store.snapshot = store.newEmpty("CropTest", 1080, 1920, 30)
        store.snapshot.items[1L] = MediaItemRecord(1L, "WidePhoto", ClipKind.IMAGE, width = 1600, height = 800)
        val c = ClipRecord(id = 10L, itemId = 1L, kind = ClipKind.IMAGE, start = 0L, duration = 3L * TPS, name = "WidePhoto")
        store.snapshot.videoLanes.first().clips += c

        val before = TimelineEdits.baseClipBox(store.snapshot, c)
        assertEquals(1080.0, before.first, 0.5)
        assertEquals(540.0, before.second, 0.5)

        // Crop horizontally to center 50% (effective 800x800 square)
        TimelineEdits.setCrop(store, 10L, CropRect(0.25, 0.0, 0.75, 1.0), merge = false)
        val after = TimelineEdits.baseClipBox(store.snapshot, c)
        assertEquals(1080.0, after.first, 0.5)
        assertEquals(1080.0, after.second, 0.5)
    }

    @Test
    fun adjustCanvasBgAnimationAndDenoiseWorkAcrossSingleAndAllClips() {
        val store = ProjectStore()
        store.snapshot = store.newEmpty("ToolsTest", 1080, 1920, 30)
        store.snapshot.items[1L] = MediaItemRecord(1L, "Vid1", ClipKind.VIDEO, width = 1080, height = 1920, hasAudio = true)
        store.snapshot.items[2L] = MediaItemRecord(2L, "Img2", ClipKind.IMAGE, width = 1080, height = 1920, hasAudio = false)
        store.snapshot.items[3L] = MediaItemRecord(3L, "Aud3", ClipKind.AUDIO, hasAudio = true)
        val c1 = ClipRecord(id = 10L, itemId = 1L, kind = ClipKind.VIDEO, start = 0L, duration = 3L * TPS, name = "Vid1")
        val c2 = ClipRecord(id = 11L, itemId = 2L, kind = ClipKind.IMAGE, start = 3L * TPS, duration = 3L * TPS, name = "Img2")
        val t1 = ClipRecord(id = 12L, itemId = 99L, kind = ClipKind.TEXT, start = 0L, duration = 2L * TPS, text = "Hello")
        val a1 = ClipRecord(id = 13L, itemId = 3L, kind = ClipKind.AUDIO, start = 0L, duration = 3L * TPS, name = "Aud3")
        store.snapshot.videoLanes.first().clips.addAll(listOf(c1, c2))
        store.snapshot.videoLanes += VideoLaneRecord(id = 50L, clips = mutableListOf(t1))
        store.snapshot.audioLanes.first().clips += a1

        // Adjust apply to all video/image clips (not text/audio)
        val adj = AdjustSettings(brightness = 25.0, contrast = 15.0, grain = 40.0)
        TimelineEdits.setAdjust(store, 10L, adj, merge = false, all = true)
        assertEquals(25.0, c1.adjust.brightness, 0.01)
        assertEquals(25.0, c2.adjust.brightness, 0.01)
        assertTrue(t1.adjust.isIdentity)

        // Canvas background
        val bg = CanvasBgSettings(mode = CanvasBgMode.GRADIENT, color = 0xFF112233u, color2 = 0xFF445566u, blur = 0.75)
        TimelineEdits.setCanvasBg(store, bg, merge = false)
        assertEquals(bg, store.snapshot.canvasBg)

        // Animation apply-to-all keeps text and video/image groups separate
        TimelineEdits.setClipAnimation(store, 10L, isIn = true, animId = "zoom_in", durationTicks = TPS, merge = false, all = true)
        assertEquals("zoom_in", c1.animIn)
        assertEquals("zoom_in", c2.animIn)
        assertEquals("", t1.animIn)

        TimelineEdits.setClipAnimation(store, 12L, isIn = false, animId = "pop", durationTicks = TPS / 2L, merge = false, all = false)
        assertEquals("pop", t1.animOut)

        // Denoise apply-to-all affects audio clips and videos with audio, not silent image clips
        TimelineEdits.setDenoise(store, 13L, amount = 0.65, merge = false, all = true)
        assertEquals(0.65, a1.denoise, 0.001)
        assertEquals(0.65, c1.denoise, 0.001)
        assertEquals(0.0, c2.denoise, 0.001)
    }

    @Test
    fun volumeKeyframesInterpolateUpdateAndSplitProperly() {
        val store = ProjectStore()
        store.snapshot = store.newEmpty("VolKfTest", 1080, 1920, 30)
        store.snapshot.items[1L] = MediaItemRecord(1L, "Voice", ClipKind.AUDIO, durationTicks = 4L * TPS, hasAudio = true)
        val clip = ClipRecord(
            id = 20L,
            itemId = 1L,
            kind = ClipKind.AUDIO,
            start = 0L,
            duration = 4L * TPS,
            name = "Voice",
            animIn = "fade",
            animOut = "fade",
        )
        store.snapshot.audioLanes.first().clips += clip

        // Toggle keyframe at 1s (inherits default 1.0), then move to 3s and drag volume to 0.2
        TimelineEdits.toggleVolumeKeyframe(store, 20L, 1L * TPS)
        assertEquals(1, clip.volumeKeyframes.size)
        assertEquals(1L * TPS, clip.volumeKeyframes[0].timeOffsetTicks)

        store.snapshot.playhead = 3L * TPS
        TimelineEdits.setVolume(store, 20L, 0.2, merge = false)
        assertEquals(2, clip.volumeKeyframes.size)

        // Midpoint at 2s should linearly interpolate halfway between 1.0 and 0.2 -> 0.6
        val midVol = TimelineEdits.effectiveVolumeAt(clip.volume, clip.volumeKeyframes, 2L * TPS)
        assertEquals(0.6, midVol, 0.01)

        // Split at 2s -> left gets [1s: 1.0, 2s: 0.6], right gets [0s: 0.6, 1s: 0.2]
        store.snapshot.playhead = 2L * TPS
        val rightId = TimelineEdits.split(store, 20L)
        val left = TimelineEdits.findClipOrThrow(store.snapshot, 20L).clip
        val right = TimelineEdits.findClipOrThrow(store.snapshot, rightId).clip

        assertEquals("", left.animOut)
        assertEquals("", right.animIn)
        assertEquals(2, left.volumeKeyframes.size)
        assertEquals(0.6, left.volumeKeyframes.last().volume, 0.01)
        assertEquals(2, right.volumeKeyframes.size)
        assertEquals(0L, right.volumeKeyframes.first().timeOffsetTicks)
        assertEquals(0.6, right.volumeKeyframes.first().volume, 0.01)
        assertEquals(1L * TPS, right.volumeKeyframes.last().timeOffsetTicks)
        assertEquals(0.2, right.volumeKeyframes.last().volume, 0.01)

        // Clear keyframes preserves evaluated volume at current playhead
        store.snapshot.playhead = 3L * TPS // 1s into right clip -> 0.2
        TimelineEdits.clearVolumeKeyframes(store, rightId)
        assertTrue(right.volumeKeyframes.isEmpty())
        assertEquals(0.2, right.volume, 0.01)
    }

    @Test
    fun projectStoreRoundTripsAllTier1FieldsThroughJson() {
        val store = ProjectStore()
        store.snapshot = store.newEmpty("SerializeTier1", 1080, 1920, 30)
        store.snapshot.canvasBg = CanvasBgSettings(
            mode = CanvasBgMode.BLUR,
            color = 0xFF102030u,
            color2 = 0xFF405060u,
            blur = 0.82,
        )
        store.snapshot.items[1L] = MediaItemRecord(1L, "Clip", ClipKind.VIDEO, durationTicks = 5L * TPS, width = 1080, height = 1920, hasAudio = true)
        store.snapshot.videoLanes.first().clips += ClipRecord(
            id = 30L,
            itemId = 1L,
            kind = ClipKind.VIDEO,
            start = 0L,
            duration = 5L * TPS,
            name = "Clip",
            adjust = AdjustSettings(
                brightness = 12.0,
                contrast = -8.0,
                saturation = 22.0,
                highlights = -15.0,
                shadows = 18.0,
                temperature = 14.0,
                tint = -6.0,
                sharpen = 35.0,
                vignette = 28.0,
                fade = 10.0,
                grain = 16.0,
            ),
            cropLeft = 0.1,
            cropTop = 0.15,
            cropRight = 0.9,
            cropBottom = 0.85,
            animIn = "slide_up",
            animInDuration = (0.7 * TPS).toLong(),
            animOut = "fade",
            animOutDuration = (0.4 * TPS).toLong(),
            denoise = 0.55,
            volumeKeyframes = mutableListOf(
                VolumeKeyframe(0L, 1.0),
                VolumeKeyframe(2L * TPS, 0.4),
            ),
        )

        val json = ProjectStore.serializeSnapshot(store.snapshot)
        val restored = ProjectStore.deserializeSnapshot(json)

        assertEquals(store.snapshot.canvasBg, restored.canvasBg)
        val rc = restored.videoLanes.first().clips.first()
        assertEquals(12.0, rc.adjust.brightness, 0.001)
        assertEquals(16.0, rc.adjust.grain, 0.001)
        assertEquals(0.1, rc.cropLeft, 0.001)
        assertEquals(0.85, rc.cropBottom, 0.001)
        assertEquals("slide_up", rc.animIn)
        assertEquals((0.7 * TPS).toLong(), rc.animInDuration)
        assertEquals("fade", rc.animOut)
        assertEquals(0.55, rc.denoise, 0.001)
        assertEquals(2, rc.volumeKeyframes.size)
        assertEquals(0.4, rc.volumeKeyframes[1].volume, 0.001)
    }

    @Test
    fun mobileSessionAudioRenderUsesDenoiseAndVolumeKeyframes() {
        val tmpDir = kotlin.io.path.createTempDirectory("vydra-tier1-mix").toFile()
        try {
            val wav = File(tmpDir, "tone.wav")
            val sampleRate = 48_000
            val frames = sampleRate * 2 // 2 seconds
            val dataSize = frames * 2
            val bb = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVE".toByteArray()).put("fmt ".toByteArray())
            bb.putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
            bb.put("data".toByteArray()).putInt(dataSize)
            for (i in 0 until frames) {
                val s = (12000.0 * sin(2.0 * PI * 440.0 * i / sampleRate)).toInt().toShort()
                bb.putShort(s)
            }
            wav.writeBytes(bb.array())

            val session = MobileSession()
            session.start(tmpDir.absolutePath)
            session.newProject("MixTier1", 1080u, 1920u, 30u)
            val clipId = session.addAudio(listOf(wav.absolutePath)).first()

            session.setDenoise(clipId, 0.5, merge = false, all = false)
            // Keyframe: 1.0 at t=0, 0.25 at t=1s
            session.toggleVolumeKeyframe(clipId, 0L)
            session.setPlayhead(TPS)
            session.setVolume(clipId, 0.25, merge = false)

            val tl = session.timeline()
            val clipInfo = tl.lanes.first { it.kind == LaneKind.AUDIO }.clips.first()
            assertEquals(0.5, clipInfo.denoise, 0.001)
            assertEquals(2, clipInfo.volumeKeyframes.size)

            val r = session.renderer()
            val startPcm = bytesToFloats(r.mix(0L, 1024u))
            val endPcm = bytesToFloats(r.mix(TPS, 1024u))
            val rmsStart = rmsTail(startPcm, 512)
            val rmsEnd = rmsTail(endPcm, 512)
            assertTrue("Expected louder start ($rmsStart) than keyframed quiet tail ($rmsEnd)", rmsStart > rmsEnd * 2.0)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun rmsTail(interleaved: FloatArray, tailFrames: Int): Double {
        val totalFrames = interleaved.size / 2
        val startFrame = (totalFrames - tailFrames).coerceAtLeast(0)
        var sum = 0.0
        var count = 0
        for (i in startFrame until totalFrames) {
            val s = interleaved[i * 2].toDouble()
            sum += s * s
            count++
        }
        return if (count == 0) 0.0 else sqrt(sum / count)
    }

    private fun bytesToFloats(bytes: ByteArray): FloatArray {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(bytes.size / 4)
        for (i in out.indices) out[i] = bb.getFloat()
        return out
    }
}
