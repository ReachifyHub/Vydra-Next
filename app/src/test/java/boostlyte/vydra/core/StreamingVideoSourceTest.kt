package boostlyte.vydra.core

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamingVideoSourceTest {
    @Test
    fun normalizeRotationWrapsNegativeAndOver360() {
        assertEquals(0, StreamingVideoSource.normalizeRotation(0))
        assertEquals(90, StreamingVideoSource.normalizeRotation(90))
        assertEquals(270, StreamingVideoSource.normalizeRotation(-90))
        assertEquals(180, StreamingVideoSource.normalizeRotation(540))
        assertEquals(0, StreamingVideoSource.normalizeRotation(360))
    }

    @Test
    fun targetDimensionsNeverUpscaleAndPreserveAspect() {
        assertEquals(540 to 960, StreamingVideoSource.targetDimensions(1080, 1920, 960))
        assertEquals(1080 to 1920, StreamingVideoSource.targetDimensions(1080, 1920, 2160))
        assertEquals(320 to 180, StreamingVideoSource.targetDimensions(1280, 720, 320))
    }

    @Test
    fun quantizeFrameUsSupportsSixtyFpsSteps() {
        val frame60Ticks = TPS / 60L
        val q0 = RenderCaches.quantizeFrameUs(0L, 16_000L)
        val q1 = RenderCaches.quantizeFrameUs(frame60Ticks, 16_000L)
        val q2 = RenderCaches.quantizeFrameUs(frame60Ticks * 2L, 16_000L)
        assertEquals(0L, q0)
        assertEquals(16_000L, q1)
        assertEquals(32_000L, q2)
    }
}
