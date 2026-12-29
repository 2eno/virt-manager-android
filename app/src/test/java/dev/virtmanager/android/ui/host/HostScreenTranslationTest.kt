package dev.virtmanager.android.ui.host

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.printToString
import dev.virtmanager.android.libvirt.DomainState
import dev.virtmanager.android.libvirt.DomainStats
import dev.virtmanager.android.libvirt.HypervisorVersion
import dev.virtmanager.android.libvirt.NodeInfo
import dev.virtmanager.android.libvirt.NodeMemStats
import dev.virtmanager.android.libvirt.VirshClient
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The host screen's bars and its Host tab follow the device's language: English by default,
 * French or German when the device uses one of them. The bars are rendered for a connection that
 * doesn't exist, so nothing is contacted; the Host tab is rendered from a fixed state. What the
 * host reports (names, versions, sizes) is the same in every language.
 */
@RunWith(RobolectricTestRunner::class)
// A tall screen, so that the whole Host tab fits without scrolling.
@Config(sdk = [34], qualifiers = "w400dp-h1200dp")
class HostScreenTranslationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun theBarsAreInEnglishByDefault() = assertBarsShow(
        buttons = listOf("Back", "Refresh", "Disconnect"),
        texts = listOf("Machines", "Host", "Networks", "Storage", "New VM"),
    )

    @Config(qualifiers = "+fr")
    @Test fun theBarsAreInFrench() = assertBarsShow(
        buttons = listOf("Retour", "Recharger", "Déconnecter"),
        texts = listOf("Machines", "Hôte", "Réseaux", "Stockage", "Nouvelle VM"),
    )

    @Config(qualifiers = "+de")
    @Test fun theBarsAreInGerman() = assertBarsShow(
        buttons = listOf("Zurück", "Aktualisieren", "Trennen"),
        texts = listOf("Maschinen", "Host", "Netzwerke", "Speicher", "Neue VM"),
    )

    @Test fun theHostTabIsInEnglishByDefault() = assertHostTabShowsExactly(
        "Host CPU", "25%", "16 logical CPUs",
        "Host memory", "24.0 GiB", "of 64.0 GiB",
        "Guests", "Running", "1 of 2", "Memory allocated", "8.0 GiB", "vCPUs in use", "6 / 16", "Committed memory",
        "Host", "Hostname", "kvm1.example", "Hypervisor", "QEMU 8.2.2", "libvirt", "libvirt 10.0.0",
        "Connection", "qemu:///system", "Architecture", "x86_64", "CPUs", "16",
        "Topology", "2 sockets · 4 cores · 2 threads",
        "Frequency", "3400 MHz", "NUMA cells", "3", "Memory", "64.0 GiB",
    )

    @Config(qualifiers = "+fr")
    @Test fun theHostTabIsInFrench() = assertHostTabShowsExactly(
        "CPU de l’hôte", "25%", "16 CPU logiques",
        "Mémoire de l’hôte", "24.0 GiB", "sur 64.0 GiB",
        "Invités", "En cours de fonctionnement", "1 sur 2", "Mémoire allouée", "8.0 GiB", "vCPU utilisés", "6 / 16", "Mémoire engagée",
        "Hôte", "Nom d’hôte", "kvm1.example", "Hyperviseur", "QEMU 8.2.2", "libvirt", "libvirt 10.0.0",
        "Connexion", "qemu:///system", "Architecture", "x86_64", "CPU", "16",
        "Topologie", "2 sockets · 4 cœurs · 2 threads",
        "Fréquence", "3400 MHz", "Cellules NUMA", "3", "Mémoire", "64.0 GiB",
    )

    @Config(qualifiers = "+de")
    @Test fun theHostTabIsInGerman() = assertHostTabShowsExactly(
        "Host-CPU", "25%", "16 logische CPUs",
        "Host-RAM", "24.0 GiB", "von 64.0 GiB",
        "Gäste", "Wird ausgeführt", "1 von 2", "Zugewiesener Arbeitsspeicher", "8.0 GiB", "Genutzte vCPUs", "6 / 16", "Zugesicherter Arbeitsspeicher",
        "Host", "Hostname", "kvm1.example", "Hypervisor", "QEMU 8.2.2", "libvirt", "libvirt 10.0.0",
        "Verbindung", "qemu:///system", "Architektur", "x86_64", "CPUs", "16",
        "Topologie", "2 Sockets · 4 Kerne · 2 Threads",
        "Frequenz", "3400 MHz", "NUMA-Zellen", "3", "Arbeitsspeicher", "64.0 GiB",
    )

    @Test fun aSingleCpuIsSingularInEnglish() =
        assertShows(state(singleCpu), "1 logical CPU", "1 socket · 1 core · 1 thread")

    @Config(qualifiers = "+fr")
    @Test fun aSingleCpuIsSingularInFrench() =
        assertShows(state(singleCpu), "1 CPU logique", "1 socket · 1 cœur · 1 thread")

    @Config(qualifiers = "+de")
    @Test fun aSingleCpuIsSingularInGerman() =
        assertShows(state(singleCpu), "1 logische CPU", "1 Socket · 1 Kern · 1 Thread")

    @Test fun theTopologyLeavesOutWhatTheHostDoesNotReport() =
        assertShows(state(node.copy(coresPerSocket = null)), "2 sockets · 2 threads")

    private val node = NodeInfo(
        cpuModel = "x86_64", cpus = 16, cpuFrequencyMHz = 3400, sockets = 2, coresPerSocket = 4,
        threadsPerCore = 2, numaCells = 3, memoryKiB = 64 * GIB,
    )
    private val singleCpu = node.copy(cpus = 1, sockets = 1, coresPerSocket = 1, threadsPerCore = 1)

    /** A host with one running VM and one that is shut off. */
    private fun state(node: NodeInfo) = HostUiState(
        loading = false,
        domains = listOf(domain("web", DomainState.RUNNING), domain("db", DomainState.SHUTOFF)),
        details = VirshClient.HostDetails(
            hostname = "kvm1.example", node = node, uri = "qemu:///system",
            version = HypervisorVersion(library = "libvirt 10.0.0", api = "QEMU 10.0.0", hypervisor = "QEMU 8.2.2"),
        ),
        hostCpuPercent = 25.0,
        hostMem = NodeMemStats(totalKiB = 64 * GIB, freeKiB = 40 * GIB, buffersKiB = 0, cachedKiB = 0),
    )

    private fun domain(name: String, state: DomainState) = DomainStats(
        name, state, cpuTimeNs = null, vcpus = 6, maxVcpus = 6, memoryKiB = 8 * GIB, maxMemoryKiB = 8 * GIB,
        rssKiB = null, unusedKiB = null, availableKiB = null, interfaces = emptyList(), blocks = emptyList(),
    )

    /** Renders the host screen and checks its icon buttons' descriptions and its other [texts]. */
    private fun assertBarsShow(buttons: List<String>, texts: List<String>) {
        compose.setContent { HostScreen("no-such-connection", onBack = {}, onOpenVm = {}, onNewVm = {}, onConsole = {}) }
        for (button in buttons) assertShown(hasContentDescription(button))
        for (text in texts) assertShown(hasText(text))
    }

    /**
     * Renders the Host tab and checks that [texts] are all its texts, in the order on screen, so
     * that a text left in English or two swapped labels are noticed as well.
     */
    private fun assertHostTabShowsExactly(vararg texts: String) {
        compose.setContent { OverviewTab(state(node)) }
        val shown = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].joinToString("") }
        assertEquals(texts.toList(), shown)
    }

    private fun assertShows(state: HostUiState, vararg texts: String) {
        compose.setContent { OverviewTab(state) }
        for (text in texts) assertShown(hasText(text))
    }

    /**
     * Waits up to 5 s for a node that matches, running the main looper meanwhile, and fails with
     * the semantics tree if there is none. The unmerged tree is searched, as the floating
     * button's label is only there.
     */
    private fun assertShown(matcher: SemanticsMatcher) {
        try {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: Throwable) {
            val trees = compose.onAllNodes(isRoot(), useUnmergedTree = true).printToString(maxDepth = Int.MAX_VALUE)
            throw AssertionError("Not shown: ${matcher.description}. Trees:\n$trees", e)
        }
    }

    private companion object {
        /** One GiB, in KiB. */
        const val GIB = 1024L * 1024
    }
}
