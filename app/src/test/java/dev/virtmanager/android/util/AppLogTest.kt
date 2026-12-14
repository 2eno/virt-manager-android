package dev.virtmanager.android.util

import dev.virtmanager.android.libvirt.CommandRunner
import dev.virtmanager.android.libvirt.ExecResult
import dev.virtmanager.android.libvirt.VirshClient
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppLogTest {
    private val lines = mutableListOf<String>()
    private val all get() = lines.joinToString("\n")

    @Before fun setUp() {
        AppLog.clearSecretsForTest()
        AppLog.minLevel = AppLog.Level.DEBUG
        AppLog.sink = AppLog.Sink { level, tag, message -> lines += "$level $tag $message" }
    }

    @After fun tearDown() {
        AppLog.clearSecretsForTest()
        AppLog.minLevel = AppLog.Level.DEBUG
    }

    @Test fun registeredSecretsAreMasked() {
        AppLog.registerSecret("s3cret-password")
        AppLog.registerSecret("my-pass-phrase")
        AppLog.i("T", "login with s3cret-password")
        AppLog.w("T", "failed", IllegalStateException("bad my-pass-phrase"))
        assertFalse(all, all.contains("s3cret-password"))
        assertFalse(all, all.contains("my-pass-phrase"))
        assertTrue(all, all.contains("login with ***"))
    }

    @Test fun errorsLogTheirClassesNotTheirMessages() {
        AppLog.e("T", "boom", RuntimeException("outer says hunter2", java.io.IOException("inner says hunter2")))
        assertFalse(all, all.contains("hunter2"))
        assertTrue(all, all.contains("RuntimeException <- IOException"))
    }

    @Test fun belowMinLevelIsDropped() {
        AppLog.minLevel = AppLog.Level.WARN
        AppLog.d("T", "debug")
        AppLog.i("T", "info")
        AppLog.w("T", "warn")
        AppLog.e("T", "error")
        assertEquals(listOf("WARN VMA/T warn", "ERROR VMA/T error"), lines)
    }

    @Test fun worksWithoutAndroid() {
        AppLog.sink = AppLog.logcat
        AppLog.e("T", "plain JVM: android.util.Log is not available") // must not throw
    }

    @Test fun virshLogsExitCodeButNeitherArgumentsNorStdin() = runBlocking {
        val runner = CommandRunner { _, _ -> ExecResult(1, "", "error: Domain not found\nerror: more\n") }
        val virsh = VirshClient(runner, "qemu:///system")
        runCatching { virsh.virsh("set-vnc-password", "vnc-pass-123", stdin = "<graphics passwd='vnc-pass-123'/>") }
        assertTrue(all, all.contains("virsh set-vnc-password failed with exit code 1: Domain not found"))
        assertFalse(all, all.contains("vnc-pass-123"))
        assertFalse(all, all.contains("more"))
    }
}
