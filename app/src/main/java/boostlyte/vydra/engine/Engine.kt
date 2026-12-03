package boostlyte.vydra.engine

import android.graphics.Bitmap
import boostlyte.vydra.core.Frame
import boostlyte.vydra.core.MobileException
import boostlyte.vydra.core.MobileSession
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The FilmCraft engine (Rust: `apps/filmcraft-android`) as the app uses it: one [MobileSession]
 * and the threads its calls run on. Never call the session from the main thread.
 */
class Engine(val session: MobileSession) {
    /** Edits run one at a time, in the order the UI issued them. */
    val commands: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    /** The preview: one picture at a time, the newest wins. */
    val preview: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

    /** Timeline filmstrips, waveforms and picker thumbnails. */
    val thumbnails: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(2)

    /** Run [block] on the session after the edits issued before it. */
    suspend fun <T> command(block: MobileSession.() -> T): T = withContext(commands) { session.block() }
}

/** Like [runCatching], but always rethrows [CancellationException] so structured concurrency stays intact. */
inline fun <T> runSuspendCatching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (ce: CancellationException) {
    throw ce
} catch (t: Throwable) {
    Result.failure(t)
}

/** A message for the user from anything the engine (or the system) threw. */
val Throwable.userMessage: String
    get() = when (this) {
        is CancellationException -> "Cancelled."
        is MobileException -> message?.takeIf { it.isNotBlank() } ?: "Something went wrong."
        else -> message?.takeIf {
            it.isNotBlank() &&
                !it.contains("Exception") &&
                !it.endsWith("was cancelled")
        } ?: "Something went wrong."
    }

/** A frame's pixels as a new bitmap. */
fun Frame.toBitmap(): Bitmap? {
    val w = width.toInt()
    val h = height.toInt()
    if (w <= 0 || h <= 0 || rgba.size < w * h * 4) return null
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    // ARGB_8888 keeps its bytes in memory as R, G, B, A: the engine's order
    b.copyPixelsFromBuffer(ByteBuffer.wrap(rgba, 0, w * h * 4))
    return b
}

/** A frame's pixels into [into] when it has the same size (no new allocation), else a new bitmap. */
fun Frame.intoBitmap(into: Bitmap?): Bitmap? {
    val w = width.toInt()
    val h = height.toInt()
    if (w <= 0 || h <= 0 || rgba.size < w * h * 4) return null
    val b = if (into != null && !into.isRecycled && into.width == w && into.height == h) into else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    b.copyPixelsFromBuffer(ByteBuffer.wrap(rgba, 0, w * h * 4))
    return b
}
