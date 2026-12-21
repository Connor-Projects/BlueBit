package bluebit.fitbit.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CoapRequestLifecycleTest {

    @Test
    fun `native listener cleanup cancels exactly once and ignores duplicate cleanup`() {
        val cancelled = mutableListOf<Long>()
        val cleanup = CoapNativeListenerCleanup { cancelled += it }

        cleanup.setNativeReference(42L)
        cleanup.cleanupOnce()
        cleanup.cleanupOnce()
        cleanup.cleanupOnce()

        assertEquals(listOf(42L), cancelled)
        assertTrue(cleanup.isCleanedUp())
    }

    @Test
    fun `native reference registered after cleanup is cancelled immediately`() {
        val cancelled = mutableListOf<Long>()
        val cleanup = CoapNativeListenerCleanup { cancelled += it }

        cleanup.cleanupOnce()
        cleanup.setNativeReference(77L)

        assertEquals(listOf(77L), cancelled)
        assertTrue(cleanup.isCleanedUp())
    }

    @Test
    fun `cleanup without native reference does not call native cancel`() {
        val cancelled = mutableListOf<Long>()
        val cleanup = CoapNativeListenerCleanup { cancelled += it }

        cleanup.cleanupOnce()

        assertTrue(cancelled.isEmpty())
        assertTrue(cleanup.isCleanedUp())
    }

    @Test
    fun `request cleanup runs on success and exception`() = runTest {
        var successCleanups = 0
        assertEquals(
            "ok",
            withCoapListenerCleanup({ successCleanups++ }) { "ok" },
        )
        assertEquals(1, successCleanups)

        var errorCleanups = 0
        assertFailsWith<IllegalStateException> {
            withCoapListenerCleanup({ errorCleanups++ }) {
                throw IllegalStateException("transport failed")
            }
        }
        assertEquals(1, errorCleanups)
    }

    @Test
    fun `request cleanup runs on coroutine cancellation`() = runTest {
        var cleanups = 0
        val job = launch {
            withCoapListenerCleanup({ cleanups++ }) {
                awaitCancellation()
            }
        }
        runCurrent()
        job.cancelAndJoin()

        assertEquals(1, cleanups)
    }

    @Test
    fun `direct cancellation exception still runs cleanup`() = runTest {
        var cleanups = 0
        assertFailsWith<CancellationException> {
            withCoapListenerCleanup({ cleanups++ }) {
                throw CancellationException("cancelled")
            }
        }
        assertEquals(1, cleanups)
    }
}
