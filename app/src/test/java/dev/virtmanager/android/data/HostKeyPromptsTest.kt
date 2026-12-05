package dev.virtmanager.android.data

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Host key questions from connections running in parallel share the app's single dialog, and
 * a question nobody waits for any more is withdrawn.
 */
class HostKeyPromptsTest {
    private val prompts = HostKeyPrompts()
    private val answers = ConcurrentHashMap<String, Boolean>()

    private fun ask(host: String, caller: Job? = null) = thread(isDaemon = true, name = "ask-$host") {
        answers[host] = prompts.ask(host, 22, "ssh-ed25519", "SHA256:$host", changed = false, hop = null, caller = caller)
    }

    private fun awaitPrompt(host: String): HostKeyPrompt {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            prompts.current.value?.takeIf { it.host == host }?.let { return it }
            Thread.sleep(10)
        }
        fail("no question for $host, showing ${prompts.current.value?.host}")
        error("unreachable")
    }

    /** Waits until [t] is parked, i.e. waits for a lock or an answer. */
    private fun awaitParked(t: Thread) {
        val deadline = System.currentTimeMillis() + 5_000
        while (t.state != Thread.State.WAITING && t.state != Thread.State.BLOCKED) {
            if (System.currentTimeMillis() > deadline) fail("${t.name} is ${t.state}")
            Thread.sleep(10)
        }
    }

    private fun assertEnds(t: Thread) {
        t.join(5_000)
        assertFalse("${t.name} is still waiting", t.isAlive)
    }

    @Test fun twoHostsAreAskedOneAfterTheOther() {
        val first = ask("nas.lan")
        val nasPrompt = awaitPrompt("nas.lan")
        val second = ask("kvm.lan")
        awaitParked(second)
        assertSame("kvm.lan must wait until nas.lan is answered", nasPrompt, prompts.current.value)

        nasPrompt.respond(true)
        assertEnds(first)
        assertEquals(true, answers["nas.lan"])

        awaitPrompt("kvm.lan").respond(false)
        assertEnds(second)
        assertEquals(false, answers["kvm.lan"])
        assertNull(prompts.current.value)
    }

    @Test fun cancellingTheCallerWithdrawsItsQuestion() = runBlocking<Unit> {
        val caller = Job()
        val asking = ask("nas.lan", caller)
        awaitPrompt("nas.lan")
        caller.cancel()
        assertEnds(asking)
        assertEquals(false, answers["nas.lan"])
        assertNull(prompts.current.value)
        // The question no longer holds the caller back.
        withTimeout(5_000) { caller.join() }
    }

    @Test fun aCancelledCallerIsAnsweredNoAtOnce() {
        val caller = Job().apply { cancel() }
        val asking = ask("nas.lan", caller)
        assertEnds(asking)
        assertEquals(false, answers["nas.lan"])
        assertNull(prompts.current.value)
    }

    @Test fun anAnsweredQuestionReleasesTheCaller() = runBlocking<Unit> {
        val caller = Job()
        val asking = ask("nas.lan", caller)
        awaitPrompt("nas.lan").respond(true)
        assertEnds(asking)
        assertEquals(true, answers["nas.lan"])
        caller.complete()
        withTimeout(5_000) { caller.join() }
        assertTrue(caller.isCompleted)
    }
}
