package dev.virtmanager.android.libvirt

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** A volume whose path can't be read must not be left behind: the caller never learns of it. */
class CreateVolumeTest {

    private class FakeHost(
        private val create: suspend () -> ExecResult = { ExecResult(0, "", "") },
        private val path: suspend () -> ExecResult = { ExecResult(0, "/pool/new.qcow2\n", "") },
        private val delete: ExecResult = ExecResult(0, "", ""),
    ) : CommandRunner {
        /** The vol-delete commands that ran to their end. */
        val deletes = mutableListOf<String>()
        override suspend fun run(command: String, stdin: String?): ExecResult = when {
            "vol-create-as" in command -> create()
            "vol-path" in command -> path()
            "vol-delete" in command -> {
                // Like a real SSH call, this gives up if its coroutine is cancelled.
                yield()
                deletes += command
                delete
            }
            else -> ExecResult(1, "", "error: unexpected command")
        }
    }

    private fun err(msg: String) = ExecResult(1, "", "error: $msg\n")

    private suspend fun FakeHost.create() = VirshClient(this, "qemu:///system").createVolume("images", "new.qcow2", 1)

    private fun FakeHost.assertNewVolumeDeletedOnce() {
        assertEquals(deletes.toString(), 1, deletes.size)
        assertTrue(deletes[0], deletes[0].endsWith("vol-delete --pool images new.qcow2"))
    }

    @Test fun returnsThePathAndKeepsTheVolume() = runBlocking {
        val host = FakeHost()
        assertEquals("/pool/new.qcow2", host.create())
        assertTrue(host.deletes.isEmpty())
    }

    @Test fun failingVolPathDeletesTheNewVolume() = runBlocking {
        val host = FakeHost(path = { err("cannot read path") })
        try {
            host.create()
            fail("expected an error")
        } catch (e: VirshException) {
            assertEquals("cannot read path", e.message)
        }
        host.assertNewVolumeDeletedOnce()
    }

    @Test fun brokenConnectionDuringVolPathDeletesTheNewVolume() = runBlocking {
        val host = FakeHost(path = { throw IOException("timed out") })
        try {
            host.create()
            fail("expected an error")
        } catch (e: IOException) {
            assertEquals("timed out", e.message)
        }
        host.assertNewVolumeDeletedOnce()
    }

    @Test fun cancellationDuringVolPathDeletesTheNewVolume() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val host = FakeHost(path = { asked.complete(Unit); awaitCancellation() })
        val job = launch { host.create() }
        asked.await()
        job.cancelAndJoin()
        host.assertNewVolumeDeletedOnce()
    }

    @Test fun failingDeleteKeepsTheOriginalError() = runBlocking {
        val host = FakeHost(path = { err("cannot read path") }, delete = err("cannot delete"))
        try {
            host.create()
            fail("expected an error")
        } catch (e: VirshException) {
            assertEquals("cannot read path", e.message)
        }
        host.assertNewVolumeDeletedOnce()
    }

    @Test fun failingVolCreateDeletesNothing() = runBlocking {
        // The name may belong to a volume that was there before.
        val host = FakeHost(create = { err("storage volume 'new.qcow2' exists already") })
        try {
            host.create()
            fail("expected an error")
        } catch (e: VirshException) {
            assertTrue(e.message!!.contains("exists already"))
        }
        assertTrue(host.deletes.isEmpty())
    }
}
