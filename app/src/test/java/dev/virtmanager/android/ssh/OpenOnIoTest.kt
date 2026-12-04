package dev.virtmanager.android.ssh

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [openOnIo], which [SshSession.connect] uses so that a cancelled caller leaves no session open.
 */
class OpenOnIoTest {
    private class Resource {
        @Volatile var closed = false
        @Volatile var closedOn: Thread? = null
    }

    @Test fun whatIsOpenedForACancelledCallerIsClosedOffTheCallersThread() = runBlocking<Unit> {
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val resource = Resource()
        // Stands for the main thread, where network calls are forbidden. Compared as an object:
        // in debug mode coroutines add their name to the thread's.
        var callerThread: Thread? = null
        Executors.newSingleThreadExecutor { Thread(it, "caller").also { t -> callerThread = t } }.asCoroutineDispatcher().use { caller ->
            val call = async(caller) {
                openOnIo(close = { it.closedOn = Thread.currentThread(); it.closed = true }) {
                    opening.countDown()
                    release.await()
                    resource
                }
            }
            assertTrue(withContext(Dispatchers.IO) { opening.await(5, TimeUnit.SECONDS) })
            call.cancel()
            release.countDown()
            val thrown = runCatching { withTimeout(5_000) { call.await() } }.exceptionOrNull()
            assertTrue("got $thrown", thrown is CancellationException)
        }
        assertTrue("the resource must be closed", resource.closed)
        assertNotNull(callerThread)
        assertNotSame(callerThread, resource.closedOn)
    }

    @Test fun anActiveCallerGetsWhatWasOpened() = runBlocking<Unit> {
        val resource = Resource()
        assertSame(resource, openOnIo(close = { it.closed = true }) { resource })
        assertFalse(resource.closed)
    }

    @Test fun anErrorWhileOpeningPassesThroughAndClosesNothing() = runBlocking<Unit> {
        val closes = AtomicInteger()
        val error = IOException("timeout: socket is not established")
        val thrown = runCatching { openOnIo<Resource>(close = { closes.incrementAndGet() }) { throw error } }.exceptionOrNull()
        // With assertions on, coroutines may rethrow a copy that has the original as its cause.
        assertTrue("got $thrown", generateSequence(thrown) { it.cause }.any { it === error })
        assertEquals(0, closes.get())
    }
}
