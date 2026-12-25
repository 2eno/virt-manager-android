package dev.virtmanager.android.data

import dev.virtmanager.android.libvirt.BlockStats
import dev.virtmanager.android.libvirt.DomainState
import dev.virtmanager.android.libvirt.DomainStats
import dev.virtmanager.android.libvirt.InterfaceStats
import dev.virtmanager.android.libvirt.NodeCpuStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MetricsTrackerTest {
    private fun stats(cpuNs: Long, rx: Long = 0, rd: Long = 0, state: DomainState = DomainState.RUNNING) = DomainStats(
        name = "vm", state = state, cpuTimeNs = cpuNs, vcpus = 2, maxVcpus = 2,
        memoryKiB = 1000, maxMemoryKiB = 1000, rssKiB = 250, unusedKiB = null, availableKiB = null,
        interfaces = listOf(InterfaceStats("vnet0", rx, 0)),
        blocks = listOf(BlockStats("vda", rd, 0, null, null)),
    )

    @Test fun computesRates() {
        val t = MetricsTracker()
        t.update(listOf(stats(0)), 0)
        // 1 s wall time, 1 s of CPU time across 2 vCPUs = 50 %
        val m = t.update(listOf(stats(1_000_000_000, rx = 2048, rd = 4096)), 1_000_000_000)["vm"]!!
        assertEquals(50.0, m.cpuPercent, 0.001)
        assertEquals(2048.0, m.netRxRate, 0.001)
        assertEquals(4096.0, m.diskReadRate, 0.001)
        assertEquals(0.25, m.memoryFraction, 0.001)
        assertEquals(1, m.cpuHistory.size)
    }

    @Test fun firstSampleAfterStartIsOnlyABaseline() {
        val t = MetricsTracker()
        // Shut off: domstats has no counters. Then the VM starts with a lot of CPU time and I/O since boot.
        t.update(listOf(stats(0, state = DomainState.SHUTOFF)), 0)
        val started = t.update(listOf(stats(90_000_000_000, rx = 1_000_000_000, rd = 1_000_000_000)), 2_000_000_000)["vm"]!!
        assertEquals(0.0, started.cpuPercent, 0.001)
        assertEquals(0.0, started.diskReadRate, 0.001)
        // The next sample is measured against it.
        val next = t.update(listOf(stats(91_000_000_000, rx = 1_000_002_048, rd = 1_000_004_096)), 3_000_000_000)["vm"]!!
        assertEquals(50.0, next.cpuPercent, 0.001)
        assertEquals(2048.0, next.netRxRate, 0.001)
        assertEquals(4096.0, next.diskReadRate, 0.001)
    }

    @Test fun guestReportedMemoryWins() {
        val s = stats(0).copy(availableKiB = 1000, unusedKiB = 600)
        assertEquals(0.4, MetricsTracker.memoryFraction(s), 0.001)
    }

    @Test fun stoppedDomainsResetToZero() {
        val t = MetricsTracker()
        t.update(listOf(stats(0)), 0)
        t.update(listOf(stats(500_000_000)), 1_000_000_000)
        val m = t.update(listOf(stats(0, state = DomainState.SHUTOFF)), 2_000_000_000)["vm"]!!
        assertEquals(0.0, m.cpuPercent, 0.0)
        assertEquals(0f, m.cpuHistory.last())
    }

    @Test fun historyIsBounded() {
        val t = MetricsTracker(capacity = 5)
        repeat(20) { i -> t.update(listOf(stats(i * 100_000_000L)), i * 1_000_000_000L) }
        assertEquals(5, t.update(listOf(stats(2_100_000_000)), 21_000_000_000)["vm"]!!.cpuHistory.size)
    }

    @Test fun hostCpu() {
        val h = HostCpuTracker()
        h.update(NodeCpuStats(100, 100, 800, 0))
        h.update(NodeCpuStats(300, 200, 1300, 0))
        // busy delta 300 of total delta 800
        assertEquals(37.5, h.percent, 0.001)
        assertTrue(h.history.isNotEmpty())
    }

    @Test fun peaksArePerDomainAndDecayOncePerPoll() {
        // Verify that one busy VM does not affect the scaling of another VM's sparklines,
        // and that adding more domains does not change existing VM metrics.
        val t = MetricsTracker()
        val now = 1_000_000_000L
        val busy = stats(1_000_000_000L, rx = 5_000_000, rd = 10_000_000).copy(name = "busy")
        val quiet = stats(1_000_000L, rx = 1, rd = 1).copy(name = "quiet")
        val m = t.update(listOf(busy, quiet), now)

        // First poll is a baseline — histories are empty by design (same as firstSampleAfterStart).
        assertEquals(0, m["busy"]!!.diskHistory.size)
        assertEquals(0, m["quiet"]!!.diskHistory.size)

        // Second poll: compute actual rates from the baseline.
        val m2 = t.update(
            listOf(stats(2_000_000_000L, rx = 5_000_000, rd = 10_000_000).copy(name = "busy"),
                   stats(2_000_000L, rx = 1, rd = 1).copy(name = "quiet")),
            now + 1_000_000_000L,
        )

        val busyM = m2["busy"]!!
        val quietM = m2["quiet"]!!

        // Busy domain's peak is its own I/O total, so its normalised disk value is 1.0.
        System.err.println("DEBUG busyM = $busyM")
        System.err.println("DEBUG busy diskHistory = ${busyM.diskHistory}")
        assertEquals(1.0, busyM.diskHistory[0].toDouble(), 0.01)
        assertEquals(1.0, busyM.netHistory[0].toDouble(), 0.01)

        // Quiet domain's I/O is tiny; with per-domain peaks its ratio is ~2/peakBusy ≈ 0.
        assertTrue(quietM.diskHistory[0] < 0.001)
        assertTrue(quietM.netHistory[0] < 0.001)

        // Third poll: both domains still present — verify decay happens once per poll.
        val m3 = t.update(
            listOf(stats(3_000_000_000L, rx = 5_000_000, rd = 10_000_000).copy(name = "busy"),
                   stats(3_000_000L, rx = 1, rd = 1).copy(name = "quiet")),
            now + 2_000_000_000L,
        )
        val busy3 = m3["busy"]!!
        val quiet3 = m3["quiet"]!!

        // Busy disk ratio stays ≈ 0.995 after one decay+update cycle.
        assertEquals(0.995, busy3.diskHistory[0].toDouble(), 0.02)

        // Quiet disk value stays ~0 (still negligible vs its own tiny peak).
        assertTrue(quiet3.diskHistory[0] < 0.001)

        // Add a fourth domain — existing VMs' metrics must not change.
        val m4 = t.update(
            listOf(stats(4_000_000_000L, rx = 5_000_000, rd = 10_000_000).copy(name = "busy"),
                   stats(4_000_000L, rx = 1, rd = 1).copy(name = "quiet"),
                   stats(5_000_000_000L, rx = 8_000_000, rd = 20_000_000).copy(name = "extra")),
            now + 3_000_000_000L,
        )
        assertEquals(busy3.diskHistory[0].toDouble(), m4["busy"]!!.diskHistory[0].toDouble(), 0.02)
        assertEquals(quiet3.diskHistory[0].toDouble(), m4["quiet"]!!.diskHistory[0].toDouble(), 0.001)
    }
}
