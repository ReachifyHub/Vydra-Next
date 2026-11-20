package boostlyte.vydra.ui.editor

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import boostlyte.vydra.core.Renderer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Plays the timeline's sound and keeps the clock the picture follows. A writer thread mixes the
 * sound in blocks ahead of the speaker; the playhead is where the speaker is, so picture and sound
 * stay together even when drawing falls behind (frames are skipped, never the sound).
 */
class Player {
    @Volatile private var track: AudioTrack? = null
    @Volatile private var running = false
    @Volatile private var firstBlockWritten = false
    @Volatile private var audioFailed = false
    @Volatile private var fatalAudioError = false
    @Volatile private var clockAnchorMs = 0L
    @Volatile private var clockAnchorTick = 0L
    @Volatile private var lastHead = 0L
    @Volatile private var lastHeadAdvanceMs = 0L
    @Volatile private var lastKnownTick = 0L

    private var writer: Thread? = null
    private var startTick = 0L
    private var endTick = 0L
    private var rate = 48_000

    val isPlaying: Boolean get() = running

    /** Start playing [r] from [from] to [to] (ticks). */
    fun start(r: Renderer, from: Long, to: Long) {
        stop()
        rate = r.sampleRate().toInt().coerceIn(8000, 192_000)
        startTick = from
        endTick = to
        lastKnownTick = from
        clockAnchorTick = from
        lastHead = 0L
        firstBlockWritten = false
        audioFailed = false
        fatalAudioError = false

        var usePcm16 = false
        var t = buildTrack(rate, pcm16 = false)
        if (t == null) {
            t = buildTrack(rate, pcm16 = true)
            usePcm16 = t != null
        }

        val now = SystemClock.elapsedRealtime()
        clockAnchorMs = now
        lastHeadAdvanceMs = now
        running = true
        track = t
        if (t == null) {
            firstBlockWritten = true
            return
        }

        val ticksPerSample = TPS / rate
        val startSample = from / ticksPerSample
        val endSample = to / ticksPerSample
        val block = 2048
        writer = Thread({
            var cursor = startSample
            var startedPlay = false
            while (running && cursor < endSample) {
                val n = minOf(block.toLong(), endSample - cursor).toInt()
                val rawFloatBytes = runCatching { r.mix(cursor, n.toUInt()) }.getOrElse { ByteArray(n * 8) }
                if (!running) break

                val outBytes = if (usePcm16) floatBytesToPcm16Bytes(rawFloatBytes) else rawFloatBytes
                val buf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
                var off = 0
                while (running && off < outBytes.size) {
                    buf.position(off)
                    val w = t.write(buf, outBytes.size - off, AudioTrack.WRITE_BLOCKING)
                    if (w < 0) {
                        clockAnchorTick = lastKnownTick
                        clockAnchorMs = SystemClock.elapsedRealtime()
                        fatalAudioError = true
                        audioFailed = true
                        return@Thread
                    }
                    if (w == 0) break
                    off += w
                }
                if (!startedPlay && running) {
                    val playOk = runCatching { t.play(); true }.getOrDefault(false)
                    val startNow = SystemClock.elapsedRealtime()
                    clockAnchorMs = startNow
                    lastHeadAdvanceMs = startNow
                    firstBlockWritten = true
                    if (!playOk) {
                        fatalAudioError = true
                        audioFailed = true
                        break
                    }
                    startedPlay = true
                }
                cursor += n
            }
            if (!startedPlay && running) {
                clockAnchorMs = SystemClock.elapsedRealtime()
                firstBlockWritten = true
                fatalAudioError = true
                audioFailed = true
            }
        }, "vydra-audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    private fun buildTrack(sampleRate: Int, pcm16: Boolean): AudioTrack? {
        val encoding = if (pcm16) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_FLOAT
        val bytesPerFrame = if (pcm16) 4 else 8
        val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, encoding)
        if (min <= 0) return null
        val size = maxOf(min, sampleRate / 2 * bytesPerFrame)
        val built = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(size)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null
        if (built.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { built.release() }
            return null
        }
        return built
    }

    private fun floatBytesToPcm16Bytes(floatBytes: ByteArray): ByteArray {
        val sampleCount = floatBytes.size / 4
        val inBuf = ByteBuffer.wrap(floatBytes).order(ByteOrder.LITTLE_ENDIAN)
        val outBytes = ByteArray(sampleCount * 2)
        val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val s = (inBuf.getFloat().coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            outBuf.putShort(s)
        }
        return outBytes
    }

    /** Where playback is now (ticks), from the speaker's position with automatic wall-clock recovery. */
    fun position(): Long {
        val t = track
        val now = SystemClock.elapsedRealtime()
        if (t == null || fatalAudioError) {
            val elapsedMs = (now - clockAnchorMs).coerceAtLeast(0L)
            return clockAnchorTick + elapsedMs * (TPS / 1000L)
        }
        if (!firstBlockWritten) {
            if (now - clockAnchorMs > 1_500L) {
                clockAnchorTick = startTick
                clockAnchorMs = now
                audioFailed = true
            }
            return startTick
        }
        val head = runCatching { t.playbackHeadPosition.toLong() and 0xffffffffL }.getOrDefault(0L)
        if (head > lastHead) {
            lastHead = head
            lastHeadAdvanceMs = now
            audioFailed = false
            val pos = startTick + head * (TPS / rate)
            lastKnownTick = pos
            return pos
        }
        if (audioFailed) {
            val elapsedMs = (now - clockAnchorMs).coerceAtLeast(0L)
            return clockAnchorTick + elapsedMs * (TPS / 1000L)
        }
        if (now - lastHeadAdvanceMs > 1_500L) {
            clockAnchorTick = lastKnownTick
            clockAnchorMs = now
            audioFailed = true
            return lastKnownTick
        }
        return lastKnownTick
    }

    val end: Long get() = endTick

    fun stop() {
        running = false
        val t = track
        track = null
        runCatching { t?.pause(); t?.flush() }
        runCatching { writer?.join(300) }
        writer = null
        runCatching { t?.release() }
    }
}
