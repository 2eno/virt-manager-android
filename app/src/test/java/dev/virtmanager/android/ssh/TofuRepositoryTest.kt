package dev.virtmanager.android.ssh

import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Trust on first use with connections running in parallel: a new host is asked about once.
 */
class TofuRepositoryTest {
    private val store = object : KnownHosts {
        val keys = ConcurrentHashMap<String, Pair<String, String>>()
        override fun lookup(hostId: String) = keys[hostId]
        override fun save(hostId: String, keyType: String, key: String) { keys[hostId] = keyType to key }
    }

    // An ssh-ed25519 host key blob as a server sends it: the type, then the 32-byte key.
    private val hostKey: ByteArray = ByteBuffer.allocate(4 + 11 + 4 + 32)
        .putInt(11).put("ssh-ed25519".toByteArray()).putInt(32).put(ByteArray(32) { it.toByte() })
        .array()

    @Test fun twoConnectionsThroughANewHostAskOnce() {
        val asked = AtomicInteger()
        val questionShown = CountDownLatch(1)
        val userAnswers = CountDownLatch(1)
        val verifier = HostKeyVerifier { _, _, _, _, _ ->
            asked.incrementAndGet()
            questionShown.countDown()
            userAnswers.await(5, TimeUnit.SECONDS)
            true
        }
        val results = ConcurrentHashMap<String, Int>()
        fun check(name: String) = thread(isDaemon = true, name = name) {
            results[name] = TofuRepository(JSch(), store, verifier, 22).check("nas.lan", hostKey)
        }

        val first = check("vm1")
        assertTrue(questionShown.await(5, TimeUnit.SECONDS))
        val second = check("vm2")
        val deadline = System.currentTimeMillis() + 5_000
        while (second.state != Thread.State.BLOCKED && second.state != Thread.State.WAITING &&
            second.state != Thread.State.TIMED_WAITING
        ) {
            if (System.currentTimeMillis() > deadline) fail("vm2 is ${second.state}")
            Thread.sleep(10)
        }
        userAnswers.countDown()
        first.join(5_000)
        second.join(5_000)
        assertFalse(first.isAlive || second.isAlive)

        assertEquals(1, asked.get())
        assertEquals(mapOf("vm1" to HostKeyRepository.OK, "vm2" to HostKeyRepository.OK), results.toMap())
    }

    @Test fun aKnownKeyIsNotAskedAbout() {
        val asked = AtomicInteger()
        val repo = TofuRepository(JSch(), store, { _, _, _, _, _ -> asked.incrementAndGet(); true }, 22)
        assertEquals(HostKeyRepository.OK, repo.check("nas.lan", hostKey))
        assertEquals(HostKeyRepository.OK, repo.check("nas.lan", hostKey))
        assertEquals(1, asked.get())
    }
}
