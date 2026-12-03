package boostlyte.vydra.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineCancellationTest {

    @Test
    fun runSuspendCatchingRethrowsCancellationException() = runBlocking {
        var caughtCancellation = false
        try {
            runSuspendCatching<Unit> {
                throw CancellationException("StandaloneCoroutine was cancelled")
            }
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
    }

    @Test
    fun runSuspendCatchingCapturesRegularExceptions() {
        val result = runSuspendCatching<Unit> {
            throw IllegalStateException("Disk full")
        }
        assertTrue(result.isFailure)
        assertEquals("Disk full", result.exceptionOrNull()?.userMessage)
    }

    @Test
    fun userMessageNeverLeaksCoroutineCancellationNames() {
        val debugCancel = CancellationException("StandaloneCoroutine was cancelled")
        val minifiedCancel = IllegalStateException("uq1 was cancelled")

        assertFalse(debugCancel.userMessage.contains("StandaloneCoroutine"))
        assertFalse(debugCancel.userMessage.contains("was cancelled"))
        assertFalse(minifiedCancel.userMessage.contains("uq1"))
        assertFalse(minifiedCancel.userMessage.contains("was cancelled"))
    }
}
