package dev.virtmanager.android.ssh

import com.jcraft.jsch.JSchException
import dev.virtmanager.android.data.ConnectionManager
import dev.virtmanager.android.libvirt.ExecResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [ExecRunner], which [SshSession.run] uses, with fake channels and without a network: the time
 * limit of a command, cancellation, and the limit on channels open at once.
 */
class ExecRunnerTest {
    /**
     * A channel whose command ends with [result] at once or, if it is null, when [finish] or
     * [close] is called: like JSch's, [await] returns once the channel is closed.
     *
     * @param opening if not null, [start] waits for it, like JSch while the server opens the channel.
     * @param failsAfterTerm the server closes the channel when the command gets TERM, and [await]
     *   throws, like JSch writing stdin to a closed channel, while [signal] still waits for the
     *   server's answer.
     */
    private class FakeChannel(
        private val result: ExecResult?,
        private val startError: Exception? = null,
        private val signalError: Exception? = null,
        private val opening: CountDownLatch? = null,
        private val failsAfterTerm: Boolean = false,
    ) : ExecChannel {
        @Volatile var command = ""
        val events = CopyOnWriteArrayList<String>()
        val started = CountDownLatch(1)
        private val ended = CountDownLatch(1)
        private val threw = CountDownLatch(1)
        @Volatile private var finishedWith: ExecResult? = null
        @Volatile private var terminated = false
        @Volatile var isClosed = false
        @Volatile var stdin: ByteArray? = null

        /** Ends the command by itself, as on the host. */
        fun finish() {
            finishedWith = ExecResult(0, "finished", "")
            ended.countDown()
        }

        override fun start(stdin: ByteArray?) {
            this.stdin = stdin
            events += "start"
            started.countDown()
            opening?.await()
            startError?.let { throw it }
        }

        override fun await(): ExecResult {
            if (result != null) return result
            ended.await()
            if (terminated && failsAfterTerm) {
                threw.countDown()
                throw IOException("channel is broken")
            }
            return finishedWith ?: ExecResult(-1, "", "")
        }

        override fun signal(name: String) {
            events += "signal $name"
            signalError?.let { throw it }
            if (failsAfterTerm) {
                terminated = true
                ended.countDown()
                threw.await(5, TimeUnit.SECONDS)
            }
        }

        override fun close() {
            events += "close"
            isClosed = true
            ended.countDown()
        }
    }

    private val opened = CopyOnWriteArrayList<FakeChannel>()
    private val latches = CopyOnWriteArrayList<CountDownLatch>()

    // Not children of runBlocking: a call that never returns would keep the test from ending.
    // Not on Dispatchers.IO either: a runner that blocks a thread inside withContext(Dispatchers.IO)
    // would then block the test's own thread when started by queued().
    private val calls = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun releaseStuckCalls() {
        latches.forEach { it.countDown() }
        opened.forEach { it.close() }
        calls.cancel()
    }

    private fun runner(maxChannels: Int = 6, timeoutMs: Long = 60_000, channel: (command: String) -> FakeChannel) =
        ExecRunner(maxChannels, timeoutMs) { command -> channel(command).also { it.command = command; opened += it } }

    private fun hanging() = FakeChannel(result = null)

    private fun ending(command: String) = FakeChannel(ExecResult(0, "out of $command", ""))

    private fun latch() = CountDownLatch(1).also { latches += it }

    private fun ExecRunner.call(command: String, stdin: String? = null) = calls.async { run(command, stdin) }

    /** Like [call], but it has reached the queue for a channel when this returns. */
    private fun ExecRunner.queued(command: String) = calls.async(start = CoroutineStart.UNDISPATCHED) { run(command, null) }

    /** The channel opened in position [index], once its command has started. */
    private fun started(index: Int): FakeChannel {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (opened.size <= index) {
            check(System.nanoTime() < deadline) { "channel $index was never opened" }
            Thread.sleep(5)
        }
        return opened[index].also { assertTrue(it.started.await(5, TimeUnit.SECONDS)) }
    }

    /** Waits up to 5 s for [condition]. */
    private fun eventually(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(5)
        }
        return true
    }

    /** What the call ended with, or null if it is still running after [ms]. */
    private suspend fun <T> Deferred<T>.within(ms: Long = 5_000): Result<T>? {
        withTimeoutOrNull(ms) { join() } ?: return null
        return runCatching { await() }
    }

    @Test fun aCommandThatNeverEndsFailsWhenItsTimeIsUp() = runBlocking<Unit> {
        val runner = runner(timeoutMs = 200) { hanging() }
        val begin = System.nanoTime()
        val outcome = runner.call("virsh vol-list nfs-pool --details").within()
        assertNotNull("the call must end", outcome)
        // An IOException, not a CancellationException that a launch would swallow without a word.
        val error = outcome!!.exceptionOrNull()
        assertTrue("got $error", error is CommandTimeoutException)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) >= 200)
        // Stopped on the host as well, then closed.
        assertEquals(listOf("start", "signal TERM", "close"), opened.single().events.take(3))
    }

    @Test fun aCancelledCallerStopsWaitingAtOnceAndItsCommandGoesOn() = runBlocking<Unit> {
        val runner = runner { hanging() }
        val call = runner.call("virsh snapshot-create-as web s1")
        val channel = started(0)
        call.cancel()
        val outcome = call.within()
        assertNotNull("a cancelled call must end at once", outcome)
        assertTrue(outcome!!.exceptionOrNull() is CancellationException)
        delay(200)
        assertEquals(listOf("start"), channel.events)
        // Once the command ends on the host, its channel is closed.
        channel.finish()
        assertTrue(eventually { channel.isClosed })
        assertFalse(channel.events.any { it.startsWith("signal") })
    }

    @Test fun aCommandWhoseCallerIsGoneIsStillStoppedWhenItsTimeIsUp() = runBlocking<Unit> {
        val runner = runner(timeoutMs = 300) { hanging() }
        val call = runner.call("virsh domstats --block")
        val channel = started(0)
        call.cancel()
        assertNotNull(call.within())
        assertTrue("got ${channel.events}", eventually { channel.isClosed })
        assertEquals(listOf("start", "signal TERM", "close"), channel.events.take(3))
    }

    @Test fun aCommandWhoseCallerIsGoneKeepsItsChannelUntilItEnds() = runBlocking<Unit> {
        val runner = runner(maxChannels = 1) { if (it == "second") ending(it) else hanging() }
        val first = runner.call("first")
        val channel = started(0)
        first.cancel()
        assertNotNull(first.within())
        val second = runner.queued("second")
        delay(200)
        assertEquals("the server still runs the first command", 1, opened.size)
        channel.finish()
        assertEquals("out of second", second.within()?.getOrNull()?.stdout)
    }

    @Test fun aCancelledCallerDoesNotWaitForTheChannelToOpen() = runBlocking<Unit> {
        val runner = runner { FakeChannel(null, opening = latch()) }
        val call = runner.call("virsh uri")
        started(0)
        call.cancel()
        assertTrue("got nothing in time", call.within(1_000)?.exceptionOrNull() is CancellationException)
    }

    @Test fun aStuckCommandGivesItsChannelBackWhenItsTimeIsUp() = runBlocking<Unit> {
        val runner = runner(maxChannels = 1, timeoutMs = 200) { if (it == "stuck") hanging() else ending(it) }
        val stuck = runner.call("stuck")
        started(0)
        val next = runner.call("next")
        assertEquals("out of next", next.within()?.getOrNull()?.stdout)
        assertTrue(stuck.within()?.exceptionOrNull() is CommandTimeoutException)
    }

    @Test fun aCallWaitingForAChannelCanBeCancelled() = runBlocking<Unit> {
        val runner = runner(maxChannels = 1) { if (it == "third") ending(it) else hanging() }
        runner.call("first")
        val first = started(0)
        val waiting = runner.queued("waiting")
        // Lets a runner that waits on another thread get there before the call is cancelled.
        delay(200)
        waiting.cancel()
        assertTrue("a waiting call must end once cancelled", waiting.within()?.exceptionOrNull() is CancellationException)
        assertEquals(1, opened.size)
        first.finish()
        // The cancelled call took no place in the queue.
        assertEquals("out of third", runner.call("third").within()?.getOrNull()?.stdout)
    }

    @Test fun noMoreThanMaxChannelsAreOpenAtOnce() = runBlocking<Unit> {
        val runner = runner(maxChannels = 2) { hanging() }
        (1..3).forEach { runner.call("cmd $it") }
        started(0)
        started(1)
        delay(200)
        assertEquals(2, opened.size)
        // Once one ends, the waiting one gets its channel.
        opened[0].finish()
        val third = started(2)
        assertEquals(setOf("cmd 1", "cmd 2", "cmd 3") - setOf(opened[0].command, opened[1].command), setOf(third.command))
    }

    @Test fun aCommandThatEndsGivesItsResultAndItsChannelIsClosed() = runBlocking<Unit> {
        val runner = runner { FakeChannel(ExecResult(3, "out", "err")) }
        assertEquals(ExecResult(3, "out", "err"), runner.call("virsh define /dev/stdin", "<domain/>").within()?.getOrNull())
        val channel = opened.single()
        assertEquals("<domain/>", channel.stdin!!.toString(Charsets.UTF_8))
        assertEquals(listOf("start", "close"), channel.events)
    }

    @Test fun aChannelThatDoesNotOpenIsClosedAndGivesItsPlaceBack() = runBlocking<Unit> {
        val refused = JSchException("channel is not opened.")
        val runner = runner(maxChannels = 1) { if (it == "refused") FakeChannel(null, startError = refused) else ending(it) }
        val error = runner.call("refused").within()?.exceptionOrNull()
        // With assertions on, coroutines may rethrow a copy that has the original as its cause.
        assertTrue("got $error", generateSequence(error) { it.cause }.any { it === refused })
        assertTrue(opened[0].isClosed)
        assertEquals("out of next", runner.call("next").within()?.getOrNull()?.stdout)
    }

    @Test fun aRefusedSignalStillClosesTheChannel() = runBlocking<Unit> {
        val runner = runner(timeoutMs = 200) { FakeChannel(null, signalError = JSchException("failed to send channel request")) }
        val outcome = runner.call("stuck").within()
        assertTrue("got $outcome", outcome?.exceptionOrNull() is CommandTimeoutException)
        assertEquals(listOf("start", "signal TERM", "close"), opened.single().events.take(3))
    }

    @Test fun anErrorFromTheChannelAfterTermDoesNotHideTheTimeout() = runBlocking<Unit> {
        val runner = runner(timeoutMs = 200) { FakeChannel(null, failsAfterTerm = true) }
        val outcome = runner.call("stuck").within()
        assertTrue("got $outcome", outcome?.exceptionOrNull() is CommandTimeoutException)
    }

    @Test fun theMessageGivesTheTimeLimitAndIsShownAsItIs() {
        val e = CommandTimeoutException(5 * 60_000L)
        assertEquals("The host didn't finish the command within 5 min.", e.message)
        // Not turned into "Connection timed out": the connection works.
        assertEquals(e.message, ConnectionManager.friendly(e))
        // As ConnectionManager.open wraps the error of its virsh check.
        val wrapped = IllegalStateException("Connected via SSH but virsh failed: ${e.message}")
        assertEquals(wrapped.message, ConnectionManager.friendly(wrapped))
    }
}
