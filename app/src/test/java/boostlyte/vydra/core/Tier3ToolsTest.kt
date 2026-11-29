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

class Tier3ToolsTest {

    @Test
    fun stickerCatalogHasUniqueIdsAndPalette() {
        assertTrue(StickerCatalog.ALL.size >= 20)
        val ids = StickerCatalog.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (def in StickerCatalog.ALL) {
            assertEquals(def, StickerCatalog.find(def.id))
        }
        assertTrue(StickerCatalog.COLOR_PALETTE.isNotEmpty())
    }

    @Test
    fun builtInSfxGeneratesValidStereoPcm16WavFiles() {
        val tmpDir = kotlin.io.path.createTempDirectory("vydra-sfx-test").toFile()
        try {
            val sampleIds = listOf("whoosh", "pop", "chime", "impact_boom")
            for (id in sampleIds) {
                val def = StickerCatalog // ensure classload
                val sfx = BuiltInSfxCatalog.find(id)
                assertNotNull("Expected SFX $id in catalog", sfx)
                val wav = BuiltInSfxCatalog.ensureSfxWav(id, tmpDir)
                assertTrue(wav.isFile && wav.length() > 44L)
                val bytes = wav.readBytes()
                assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
                assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
                assertEquals("fmt ", String(bytes, 12, 4, Charsets.US_ASCII))
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(2.toShort(), bb.getShort(22)) // stereo
                assertEquals(BuiltInSfxCatalog.SAMPLE_RATE, bb.getInt(24))
                assertEquals(16.toShort(), bb.getShort(34)) // 16-bit
                val dataSize = bb.getInt(40)
                assertEquals(bytes.size - 44, dataSize)

                var peak = 0
                var pos = 44
                while (pos + 1 < bytes.size) {
                    val sample = abs(bb.getShort(pos).toInt())
                    if (sample > peak) peak = sample
                    pos += 2
                }
                assertTrue("Expected audible waveform for $id, got peak=$peak", peak > 500)

                // Subsequent call reuses existing file
                val cached = BuiltInSfxCatalog.ensureSfxWav(id, tmpDir)
                assertEquals(wav.absolutePath, cached.absolutePath)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun voiceAudioProcessorTransformsSignalSafelyWithoutNans() {
        val rate = 48_000
        val frames = 8_192
        val base = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val s = (0.35 * sin(2.0 * PI * 320.0 * i / rate) + 0.15 * sin(2.0 * PI * 1400.0 * i / rate)).toFloat()
            base[i * 2] = s
            base[i * 2 + 1] = s
        }

        for (preset in VoiceEffectPreset.entries) {
            val buf = base.copyOf()
            val fx = AudioEqSettings(preset = preset, bassDb = 3.0, midDb = -2.0, trebleDb = 4.0)
            VoiceAudioProcessor.processInPlace(buf, frames, rate, fx)
            var energy = 0.0
            for (v in buf) {
                assertFalse("NaN in $preset", v.isNaN())
                assertFalse("Inf in $preset", v.isInfinite())
                assertTrue("Sample out of bounds in $preset: $v", v in -1.25f..1.25f)
                energy += (v * v).toDouble()
            }
            assertTrue("Silent output for $preset", energy > 1.0)
        }
    }

    @Test
    fun beatDetectorFindsPeriodicBeatsAndRejectsSilence() {
        val hopSec = 0.020
        val count = 200 // 4.0s
        val silent = FloatArray(count) { 0.002f }
        assertTrue(BeatDetector.detectOnsetTimesFromEnergies(silent, hopSec).isEmpty())

        // Synthetic 120 BPM track (beat every 0.50s = every 25 hops starting at hop 10)
        val energies = FloatArray(count) { 0.05f }
        val expectedBeats = listOf(10, 35, 60, 85, 110, 135, 160, 185)
        for (b in expectedBeats) {
            energies[b] = 0.85f
            if (b + 1 < count) energies[b + 1] = 0.45f
            if (b + 2 < count) energies[b + 2] = 0.20f
        }
        val detected = BeatDetector.detectOnsetTimesFromEnergies(energies, hopSec)
        assertEquals(expectedBeats.size, detected.size)
        for (i in expectedBeats.indices) {
            assertEquals(expectedBeats[i] * hopSec, detected[i], 0.03)
        }
    }

    @Test
    fun timelineEditsHandleStickersAdjustmentBeatSplitsVoiceFxAndRoundTrip() {
        val store = ProjectStore()
        store.snapshot = store.newEmpty("Tier3Flow", 1080, 1920, 30)
        val snap = store.snapshot
        snap.items[1L] = MediaItemRecord(1L, "Aud", ClipKind.AUDIO, durationTicks = 6L * TPS, hasAudio = true)
        snap.items[2L] = MediaItemRecord(2L, "Vid", ClipKind.VIDEO, durationTicks = 6L * TPS, width = 1080, height = 1920, hasAudio = true)
        val vid = ClipRecord(id = 10L, itemId = 2L, kind = ClipKind.VIDEO, start = 0L, duration = 6L * TPS, name = "Vid")
        val aud = ClipRecord(id = 11L, itemId = 1L, kind = ClipKind.AUDIO, start = 0L, duration = 6L * TPS, name = "Aud")
        snap.videoLanes.first().clips += vid
        snap.audioLanes.first().clips += aud

        // Add sticker & update style
        val stickerId = TimelineEdits.addSticker(store, "star", 0xFFFACC15u)
        val sticker = TimelineEdits.findClipOrThrow(store.snapshot, stickerId).clip
        assertEquals(ClipKind.STICKER, sticker.kind)
        assertEquals("star", sticker.stickerId)
        assertEquals(0xFFFACC15u, sticker.stickerColor)
        val box = TimelineEdits.baseClipBox(store.snapshot, sticker)
        assertTrue(box.first > 300.0 && abs(box.first - box.second) < 1.0)

        TimelineEdits.setSticker(store, stickerId, "badge_live", 0xFFEF4444u)
        assertEquals("badge_live", sticker.stickerId)
        assertEquals(0xFFEF4444u, sticker.stickerColor)

        // Add adjustment layer & verify adjust/filter/effect work on it
        val adjId = TimelineEdits.addAdjustmentClip(store)
        val adj = TimelineEdits.findClipOrThrow(store.snapshot, adjId).clip
        assertEquals(ClipKind.ADJUSTMENT, adj.kind)
        TimelineEdits.setAdjust(store, adjId, AdjustSettings(contrast = 20.0, saturation = 15.0), merge = false, all = false)
        TimelineEdits.setFilter(store, adjId, "warm", 80.0, merge = false, all = false)
        assertEquals(20.0, adj.adjust.contrast, 0.01)
        assertEquals("warm", adj.filter)

        // Beat markers toggle & split partitioning
        TimelineEdits.setBeatMarkers(store, 11L, listOf(1L * TPS, 2L * TPS, 4L * TPS, 5L * TPS))
        assertEquals(4, aud.beatMarkers.size)
        store.snapshot.playhead = 3L * TPS
        val rightAudId = TimelineEdits.split(store, 11L)
        val leftAud = TimelineEdits.findClipOrThrow(store.snapshot, 11L).clip
        val rightAud = TimelineEdits.findClipOrThrow(store.snapshot, rightAudId).clip
        assertEquals(listOf(1L * TPS, 2L * TPS), leftAud.beatMarkers)
        assertEquals(listOf(1L * TPS, 2L * TPS), rightAud.beatMarkers) // 4s-3s, 5s-3s

        // Voice FX apply to all affects audio & audible video clips, not silent sticker/adjustment
        val fx = AudioEqSettings(preset = VoiceEffectPreset.EQ_VOCAL_CRISP, bassDb = -2.0, midDb = 3.0, trebleDb = 4.5)
        TimelineEdits.setAudioEffect(store, 11L, fx, merge = false, all = true)
        assertEquals(VoiceEffectPreset.EQ_VOCAL_CRISP, leftAud.audioEffect.preset)
        assertEquals(VoiceEffectPreset.EQ_VOCAL_CRISP, rightAud.audioEffect.preset)
        assertEquals(VoiceEffectPreset.EQ_VOCAL_CRISP, vid.audioEffect.preset)
        assertEquals(VoiceEffectPreset.NONE, sticker.audioEffect.preset)

        // Round-trip JSON persistence
        val json = ProjectStore.serializeSnapshot(store.snapshot)
        val restored = ProjectStore.deserializeSnapshot(json)
        val rSticker = TimelineEdits.findClipOrThrow(restored, stickerId).clip
        val rAdj = TimelineEdits.findClipOrThrow(restored, adjId).clip
        val rLeftAud = TimelineEdits.findClipOrThrow(restored, 11L).clip
        assertEquals(ClipKind.STICKER, rSticker.kind)
        assertEquals("badge_live", rSticker.stickerId)
        assertEquals(0xFFEF4444u, rSticker.stickerColor)
        assertEquals(ClipKind.ADJUSTMENT, rAdj.kind)
        assertEquals("warm", rAdj.filter)
        assertEquals(listOf(1L * TPS, 2L * TPS), rLeftAud.beatMarkers)
        assertEquals(VoiceEffectPreset.EQ_VOCAL_CRISP, rLeftAud.audioEffect.preset)
        assertEquals(4.5, rLeftAud.audioEffect.trebleDb, 0.01)
    }

    @Test
    fun mobileSessionMixProcessesSfxWithVoiceFx() {
        val tmpDir = kotlin.io.path.createTempDirectory("vydra-tier3-mix").toFile()
        try {
            val sfxWav = BuiltInSfxCatalog.ensureSfxWav("riser", File(tmpDir, "sfx"))
            val session = MobileSession()
            session.start(tmpDir.absolutePath)
            session.newProject("MixTier3", 1080u, 1920u, 30u)
            val clipId = session.addAudio(listOf(sfxWav.absolutePath)).first()
            session.setAudioEffect(
                clipId,
                AudioEqSettings(preset = VoiceEffectPreset.VOICE_ROBOT, bassDb = 2.0, midDb = 4.0, trebleDb = 1.0),
                merge = false,
                all = false,
            )

            val tl = session.timeline()
            val clip = tl.lanes.first { it.kind == LaneKind.AUDIO }.clips.first()
            assertEquals(VoiceEffectPreset.VOICE_ROBOT, clip.audioEffect.preset)

            val r = session.renderer()
            val pcmBytes = r.mix((0.25 * TPS).toLong() / (TPS / 48_000L), 2048u)
            val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
            var sumSq = 0.0
            for (i in 0 until pcmBytes.size / 4) {
                val sample = bb.getFloat()
                assertFalse(sample.isNaN())
                sumSq += (sample * sample).toDouble()
            }
            val rms = sqrt(sumSq / (pcmBytes.size / 4))
            assertTrue("Expected audible mixed PCM for SFX + Voice FX, got rms=$rms", rms > 0.01)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
