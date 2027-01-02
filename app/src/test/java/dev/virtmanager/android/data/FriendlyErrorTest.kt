package dev.virtmanager.android.data

import dev.virtmanager.android.libvirt.VirshException
import org.junit.Assert.assertEquals
import org.junit.Test

class FriendlyErrorTest {
    private val virshTexts = listOf(
        "error: Timed out during operation: cannot acquire state change lock",
        "error: unable to connect to server at 'nas:16509': Connection refused",
        "error: Cannot recv data: No route to host",
        "error: Domain 'timeout-test' is already running",
    )

    @Test fun virshErrorsKeepTheirText() {
        virshTexts.forEach { assertEquals(it, ConnectionManager.friendly(VirshException(it))) }
    }

    @Test fun failedVirshCheckKeepsItsText() {
        virshTexts.forEach {
            val t = ConnectionManager.virshCheckFailed(VirshException(it))
            assertEquals("Connected via SSH but virsh failed: $it", ConnectionManager.friendly(t))
        }
    }

    @Test fun failedVirshCheckStillClassifiesSshErrors() {
        val t = ConnectionManager.virshCheckFailed(java.io.IOException("timeout: socket is not established"))
        assertEquals("Connection timed out", ConnectionManager.friendly(t))
    }
}
