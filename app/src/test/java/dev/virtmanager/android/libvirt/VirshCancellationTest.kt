package dev.virtmanager.android.libvirt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VirshCancellationTest {

    @Test fun cancellingACallRunsNoFurtherCommand() = runBlocking {
        val commands = mutableListOf<String>()
        val waiting = CompletableDeferred<Unit>()
        val runner = CommandRunner { command, _ ->
            commands += command
            if ("snapshot-current" in command) {
                waiting.complete(Unit)
                awaitCancellation()
            }
            ExecResult(0, "", "")
        }
        var returned = false
        val call = launch {
            VirshClient(runner, "qemu:///system").snapshots("vm")
            returned = true
        }
        waiting.await()
        call.cancelAndJoin()

        assertFalse(returned)
        assertEquals(listOf("LC_ALL=C virsh -q -c qemu:///system snapshot-current --name vm"), commands)
    }
}
