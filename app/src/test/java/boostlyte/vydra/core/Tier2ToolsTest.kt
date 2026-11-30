package boostlyte.vydra.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Tier2ToolsTest {

    @Test
    fun speedCurveMathRoundTripsSourceSpanAndSplitsMonotonically() {
        val montage = SpeedCurveMath.PRESETS.first { it.id == "montage" }.points
        val norm = SpeedCurveMath.normalize(montage)
        assertEquals(0.0, norm.first().pos, 1e-6)
        assertEquals(1.0, norm.last().pos, 1e-6)

        val srcSpan = 4L * TPS
        val clipDur = SpeedCurveMath.durationTicksForSourceSpan(srcSpan, 1.0, norm)
        val recoveredSpan = SpeedCurveMath.sourceSpanTicksForClip(clipDur, 1.0, norm)
        assertTrue("Expected recovered source span ($recoveredSpan) close to $srcSpan", kotlin.math.abs(recoveredSpan - srcSpan) < TPS / 10)

        var prevU = -1.0
        for (step in 0..20) {
            val tick = clipDur * step / 20L
            val u = SpeedCurveMath.sourceProgressAtTimelineTick(tick, clipDur, norm)
            assertTrue("Expected non-decreasing source progress at step $step ($prevU -> $u)", u >= prevU - 1e-6)
            prevU = u
        }
        assertEquals(0.0, SpeedCurveMath.sourceProgressAtTimelineTick(0L, clipDur, norm), 1e-4)
        assertEquals(1.0, SpeedCurveMath.sourceProgressAtTimelineTick(clipDur, clipDur, norm), 1e-4)

        val (left, right) = SpeedCurveMath.splitCurveAtTimelineTick(clipDur / 2L, clipDur, norm)
        assertTrue(left.size >= 2)
        assertTrue(right.size >= 2)
        assertEquals(left.last().speed, right.first().speed, 0.05)
    }

    @Test
    fun visualKeyframesInterpolateUpdateScaleAspectAndSplitProperly() {
        val store = ProjectStore()
        store.snapshot = store.newEmpty("VisKfTest", 1080, 1920, 30)
        store.snapshot.items[1L] = MediaItemRecord(1L, "Overlay", ClipKind.IMAGE, durationTicks = 4L * TPS, width = 1080, height = 1080)
        val overlayLane = VideoLaneRecord(id = 5L)
        val c = ClipRecord(
            id = 10L,
            itemId = 1L,
            kind = ClipKind.IMAGE,
            start = 0L,
            duration = 4L * TPS,
            name = "Overlay",
            posX = 200.0,
            posY = 400.0,
            scale = 0.5,
            rotation = 0.0,
            opacity = 1.0,
        )
        overlayLane.clips += c
        store.snapshot.videoLanes += overlayLane

        // Toggle keyframe at t=0s, then move playhead to t=4s and update placement & opacity
        TimelineEdits.toggleVisualKeyframe(store, 10L, 0L)
        assertEquals(1, c.visualKeyframes.size)

        store.snapshot.playhead = 4L * TPS
        TimelineEdits.setPlacement(store, 10L, 600.0, 1200.0, 1.5, 90.0, merge = false)
        TimelineEdits.setOpacity(store, 10L, 0.2, merge = false, all = false)
        assertEquals(2, c.visualKeyframes.size)

        // Smoothstep at midpoint (t=2s, s=0.5) should be exact midpoint
        val mid = TimelineEdits.effectiveTransformAt(store.snapshot, c, 2L * TPS)
        assertEquals(400.0, mid.posX, 0.5)
        assertEquals(800.0, mid.posY, 0.5)
        assertEquals(1.0, mid.scale, 0.01)
        assertEquals(45.0, mid.rotation, 0.1)
        assertEquals(0.6, mid.opacity, 0.01)

        // Split at 2s preserves interpolated boundary on both clips
        store.snapshot.playhead = 2L * TPS
        val rightId = TimelineEdits.split(store, 10L)
        val left = TimelineEdits.findClipOrThrow(store.snapshot, 10L).clip
        val right = TimelineEdits.findClipOrThrow(store.snapshot, rightId).clip
        assertEquals(2, left.visualKeyframes.size)
        assertEquals(2, right.visualKeyframes.size)
        assertEquals(400.0, left.visualKeyframes.last().posX, 0.5)
        assertEquals(400.0, right.visualKeyframes.first().posX, 0.5)
        assertEquals(0L, right.visualKeyframes.first().timeOffsetTicks)
        assertEquals(2L * TPS, right.visualKeyframes.last().timeOffsetTicks)

        // Switching aspect ratio scales keyframe coordinates proportionally
        TimelineEdits.setAspect(store, 16, 9) // 1920x1080
        assertEquals(400.0 * (1920.0 / 1080.0), right.visualKeyframes.first().posX, 1.0)
        assertEquals(800.0 * (1080.0 / 1920.0), right.visualKeyframes.first().posY, 1.0)

        // Switching overlay clip to main clears visual keyframes
        TimelineEdits.switchTrack(store, rightId)
        assertTrue(right.visualKeyframes.isEmpty())
    }

    @Test
    fun speedCurveMaskBlendAndChromaKeyApplyCleanly() {
        val store = ProjectStore()
        store.snapshot = store.newEmpty("Tier2Apply", 1080, 1920, 30)
        store.snapshot.items[1L] = MediaItemRecord(1L, "Vid1", ClipKind.VIDEO, durationTicks = 6L * TPS, width = 1080, height = 1920, hasAudio = true)
        store.snapshot.items[2L] = MediaItemRecord(2L, "Img2", ClipKind.IMAGE, durationTicks = 4L * TPS, width = 1080, height = 1920)
        val c1 = ClipRecord(id = 20L, itemId = 1L, kind = ClipKind.VIDEO, start = 0L, duration = 6L * TPS, name = "Vid1")
        val c2 = ClipRecord(id = 21L, itemId = 2L, kind = ClipKind.IMAGE, start = 6L * TPS, duration = 4L * TPS, name = "Img2")
        store.snapshot.videoLanes.first().clips.addAll(listOf(c1, c2))

        // Speed curve shortens video and ripples c2 start time
        val bullet = SpeedCurveMath.PRESETS.first { it.id == "bullet" }.points
        TimelineEdits.setSpeedCurve(store, 20L, bullet)
        assertTrue(c1.speedCurve.size >= 2)
        assertEquals(c1.duration, c2.start)

        // Mask & Blend apply to all visual clips
        val mask = MaskSettings(shape = MaskShape.HEART, centerX = 0.4, centerY = 0.6, scaleX = 0.8, scaleY = 0.8, feather = 0.2, invert = true)
        TimelineEdits.setMask(store, 20L, mask, merge = false, all = true)
        assertEquals(MaskShape.HEART, c1.mask.shape)
        assertEquals(MaskShape.HEART, c2.mask.shape)
        assertTrue(c2.mask.invert)

        TimelineEdits.setBlendMode(store, 20L, BlendModeKind.SCREEN, all = true)
        assertEquals(BlendModeKind.SCREEN, c1.blendMode)
        assertEquals(BlendModeKind.SCREEN, c2.blendMode)

        val ck = ChromaKeySettings(enabled = true, keyColor = 0xFF00D040u, similarity = 0.42, smoothness = 0.18, spill = 0.5)
        TimelineEdits.setChromaKey(store, 20L, ck, merge = false, all = false)
        assertTrue(c1.chromaKey.enabled)
        assertFalse(c2.chromaKey.enabled)
        assertEquals(0.42, c1.chromaKey.similarity, 0.001)
    }

    @Test
    fun projectStoreRoundTripsAllTier2FieldsAndAnimatedCaptionLook() {
        val store = ProjectStore()
        store.snapshot = store.newEmpty("SerializeTier2", 1080, 1920, 30)
        store.snapshot.items[1L] = MediaItemRecord(1L, "Vid", ClipKind.VIDEO, durationTicks = 5L * TPS, width = 1080, height = 1920, hasAudio = true)
        store.snapshot.videoLanes.first().clips += ClipRecord(
            id = 40L,
            itemId = 1L,
            kind = ClipKind.VIDEO,
            start = 0L,
            duration = 5L * TPS,
            name = "Vid",
            visualKeyframes = mutableListOf(
                VisualKeyframe(0L, 540.0, 960.0, 1.0, 0.0, 1.0),
                VisualKeyframe(2L * TPS, 300.0, 600.0, 1.4, -15.0, 0.75),
            ),
            speedCurve = mutableListOf(
                SpeedCurvePoint(0.0, 1.0),
                SpeedCurvePoint(0.5, 3.0),
                SpeedCurvePoint(1.0, 1.0),
            ),
            mask = MaskSettings(
                shape = MaskShape.STAR,
                centerX = 0.45,
                centerY = 0.55,
                scaleX = 0.85,
                scaleY = 0.85,
                rotation = 22.5,
                feather = 0.25,
                cornerRadius = 0.2,
                invert = true,
            ),
            blendMode = BlendModeKind.SOFT_LIGHT,
            chromaKey = ChromaKeySettings(
                enabled = true,
                keyColor = 0xFF0058FFu,
                similarity = 0.4,
                smoothness = 0.22,
                spill = 0.65,
            ),
        )
        store.snapshot.captionTrack = CaptionTrackRecord(
            id = 90L,
            look = CaptionLook(
                scale = 1.25,
                position = CaptionPosition.MIDDLE,
                background = false,
                style = CaptionAnimStyle.KARAOKE_BOX,
                highlightColor = 0xFF38BDF8u,
                textColor = 0xFFFFFFFFu,
            ),
        )

        val json = ProjectStore.serializeSnapshot(store.snapshot)
        val restored = ProjectStore.deserializeSnapshot(json)

        val rc = restored.videoLanes.first().clips.first()
        assertEquals(2, rc.visualKeyframes.size)
        assertEquals(300.0, rc.visualKeyframes[1].posX, 0.001)
        assertEquals(0.75, rc.visualKeyframes[1].opacity, 0.001)
        assertEquals(3, rc.speedCurve.size)
        assertEquals(3.0, rc.speedCurve[1].speed, 0.001)
        assertEquals(MaskShape.STAR, rc.mask.shape)
        assertEquals(22.5, rc.mask.rotation, 0.001)
        assertTrue(rc.mask.invert)
        assertEquals(BlendModeKind.SOFT_LIGHT, rc.blendMode)
        assertTrue(rc.chromaKey.enabled)
        assertEquals(0xFF0058FFu, rc.chromaKey.keyColor)
        assertEquals(0.65, rc.chromaKey.spill, 0.001)

        val rLook = restored.captionTrack!!.look
        assertEquals(CaptionAnimStyle.KARAOKE_BOX, rLook.style)
        assertEquals(0xFF38BDF8u, rLook.highlightColor)
        assertEquals(CaptionPosition.MIDDLE, rLook.position)
    }

    @Test
    fun hitTestOverlayRespectsLanePriorityAndRotatedBounds() {
        val store = ProjectStore().apply { snapshot = newEmpty("HitTest", 1080, 1920, 30) }
        val lowerLane = VideoLaneRecord(id = 2L).also { store.snapshot.videoLanes.add(it) }
        val upperLane = VideoLaneRecord(id = 3L).also { store.snapshot.videoLanes.add(it) }
        lowerLane.clips += ClipRecord(
            id = 101L,
            itemId = 0L,
            kind = ClipKind.STICKER,
            start = 0L,
            duration = 4L * TPS,
            name = "Lower",
            stickerId = "star",
            posX = 540.0,
            posY = 960.0,
            scale = 1.0,
            rotation = 0.0,
        )
        upperLane.clips += ClipRecord(
            id = 102L,
            itemId = 0L,
            kind = ClipKind.STICKER,
            start = 0L,
            duration = 4L * TPS,
            name = "Upper",
            stickerId = "heart",
            posX = 560.0,
            posY = 960.0,
            scale = 1.0,
            rotation = 45.0,
        )

        val topHit = TimelineEdits.hitTestOverlay(store, TPS, 560.0, 960.0, padPx = 0.0)
        assertEquals(102L, topHit?.first)

        val miss = TimelineEdits.hitTestOverlay(store, TPS, 50.0, 50.0, padPx = 0.0)
        assertEquals(null, miss)
    }
}
