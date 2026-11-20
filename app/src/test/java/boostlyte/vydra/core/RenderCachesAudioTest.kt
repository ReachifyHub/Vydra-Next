package boostlyte.vydra.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderCachesAudioTest {

    @Test
    fun lowRamProfileTriggersOn2GbDevicesAndScalesLimits() {
        val twoGb = RenderCaches.memoryProfileFor(isLowRamFlag = true, totalRamBytes = 2L * 1024L * 1024L * 1024L)
        assertTrue(twoGb.isLowRam)
        assertTrue(twoGb.maxAudioStreams in 1..4)
        assertTrue(twoGb.maxPeakBuckets >= 16_384)
        assertTrue(twoGb.audioChunksPerStream >= 2)

        val twoGbWithoutFlag = RenderCaches.memoryProfileFor(isLowRamFlag = false, totalRamBytes = 1_900_000_000L)
        assertTrue(twoGbWithoutFlag.isLowRam)

        val highRam = RenderCaches.memoryProfileFor(isLowRamFlag = false, totalRamBytes = 8_000_000_000L)
        assertFalse(highRam.isLowRam)
        assertTrue(highRam.stillsCacheBytes > twoGb.stillsCacheBytes)
        assertTrue(highRam.videoFramesCacheBytes > twoGb.videoFramesCacheBytes)
        assertTrue(highRam.maxAudioStreams > twoGb.maxAudioStreams)
    }

    @Test
    fun rescaleFrameIndexPreservesTimelinePositionWhenSampleRateDoubles() {
        // E.g. HE-AAC SBR reporting 24kHz before output format change switches to 48kHz
        assertEquals(0L, RenderCaches.rescaleFrameIndex(0L, 24_000, 48_000))
        assertEquals(48_000L, RenderCaches.rescaleFrameIndex(24_000L, 24_000, 48_000))
        assertEquals(24_000L, RenderCaches.rescaleFrameIndex(48_000L, 48_000, 24_000))
        assertEquals(12_345L, RenderCaches.rescaleFrameIndex(12_345L, 48_000, 48_000))
    }

    @Test
    fun shouldLatchEofOnlyOnGenuineDecoderEos() {
        assertFalse(StreamingAudioSource.shouldLatchEof(decoderSawEos = false))
        assertTrue(StreamingAudioSource.shouldLatchEof(decoderSawEos = true))
    }
}
