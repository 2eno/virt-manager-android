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

    /** A VM whose disk and net counters both stand at [bytes]. */
    private fun vm(name: String, bytes: Long) = stats(0, rx = bytes, rd = bytes).copy(name = name)

    @Test fun historyIsScaledToTheDomainsOwnPeak() {
        val alone = MetricsTracker()
        val shared = MetricsTracker()
        fun poll(sec: Long, quietBytes: Long, busyBytes: Long): Pair<DomainMetrics, DomainMetrics> {
            val a = alone.update(listOf(vm("quiet", quietBytes)), sec * 1_000_000_000)
            val s = shared.update(listOf(vm("quiet", quietBytes), vm("busy", busyBytes)), sec * 1_000_000_000)
            return a.getValue("quiet") to s.getValue("quiet")
        }
        poll(0, quietBytes = 0, busyBytes = 0)
        poll(1, quietBytes = 1_000, busyBytes = 10_000_000)
        // The quiet VM now does half of its own earlier rate.
        val (a, s) = poll(2, quietBytes = 1_500, busyBytes = 20_000_000)

        val expected = 500 / 1_000.0
        assertEquals(expected, s.diskHistory.last().toDouble(), 0.001)
        assertEquals(expected, s.netHistory.last().toDouble(), 0.001)
        assertEquals(a.diskHistory.last(), s.diskHistory.last())
        assertEquals(a.netHistory.last(), s.netHistory.last())
    }

    /** Feeds a tracker one poll per second, with disk and net both moving at the given rate. */
    private inner class Feed(private val t: MetricsTracker) {
        private val bytes = mutableMapOf<String, Long>()
        private var sec = 0L

        fun poll(vararg rates: Pair<String, Long>): Map<String, DomainMetrics> {
            val domains = rates.map { (name, rate) ->
                val total = (bytes[name] ?: 0L) + rate
                bytes[name] = total
                stats(0, rx = total, rd = total).copy(name = name)
            }
            return t.update(domains, sec++ * 1_000_000_000)
        }
    }

    @Test fun laterPeakRescalesOlderPoints() {
        val feed = Feed(MetricsTracker())
        feed.poll("vm" to 0)
        feed.poll("vm" to 1_000)
        val m = feed.poll("vm" to 100_000_000).getValue("vm")

        for (history in listOf(m.diskHistory, m.netHistory)) {
            assertEquals(2, history.size)
            assertTrue(history[0] < 0.001f)
            assertEquals(1f, history[1], 0f)
        }
    }

    @Test fun historyStaysWithinZeroAndOne() {
        val feed = Feed(MetricsTracker(capacity = 5))
        feed.poll("vm" to 0)
        for (rate in listOf(0L, 0L, 1L, 5_000_000_000, 0L, 3L, 70_000L, 2L, 0L, 0L, 0L, 0L, 0L)) {
            val m = feed.poll("vm" to rate).getValue("vm")
            for (v in m.diskHistory + m.netHistory) assertTrue("$v", v in 0f..1f)
        }
    }

    @Test fun idleHistoryIsZero() {
        val feed = Feed(MetricsTracker())
        feed.poll("vm" to 0)
        val m = feed.poll("vm" to 0).getValue("vm")

        assertEquals(listOf(0f), m.diskHistory)
        assertEquals(listOf(0f), m.netHistory)
    }

    @Test fun scaleRecoversOnceTheSpikeLeavesTheWindow() {
        val feed = Feed(MetricsTracker())
        feed.poll("vm" to 0)
        feed.poll("vm" to 100_000_000)
        repeat(58) { feed.poll("vm" to 1_000) }
        // The window holds 60 samples: here the spike is still the oldest of them.
        val before = feed.poll("vm" to 1_000).getValue("vm")
        for (history in listOf(before.diskHistory, before.netHistory)) {
            assertEquals(1f, history.first(), 0f)
            assertTrue(history.last() < 0.001f)
        }
        val last = feed.poll("vm" to 1_000).getValue("vm")

        for (history in listOf(last.diskHistory, last.netHistory)) {
            assertEquals(List(60) { 1f }, history)
        }
    }

    @Test fun shutOffSamplesStayInTheWindowAsZeros() {
        val t = MetricsTracker()
        t.update(listOf(vm("vm", 0)), 0)
        t.update(listOf(vm("vm", 1_000)), 1_000_000_000)
        val m = t.update(listOf(stats(0, state = DomainState.SHUTOFF)), 2_000_000_000).getValue("vm")

        assertEquals(listOf(1f, 0f), m.diskHistory)
        assertEquals(listOf(1f, 0f), m.netHistory)
    }

    @Test fun removedDomainsLoseTheirPeaks() {
        val t = MetricsTracker()
        t.update(listOf(vm("vm", 0)), 0)
        t.update(listOf(vm("vm", 10_000_000)), 1_000_000_000)
        t.update(emptyList(), 2_000_000_000)
        t.update(listOf(vm("vm", 0)), 3_000_000_000)
        val m = t.update(listOf(vm("vm", 1_000)), 4_000_000_000).getValue("vm")

        assertEquals(1.0, m.diskHistory.last().toDouble(), 0.001)
        assertEquals(1.0, m.netHistory.last().toDouble(), 0.001)
    }
}
