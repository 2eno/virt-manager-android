package dev.virtmanager.android.ui.hw

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.virtmanager.android.libvirt.CommandRunner
import dev.virtmanager.android.libvirt.ExecResult
import dev.virtmanager.android.libvirt.VirshClient
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unsaved input on the hardware pages survives activity recreation (dark mode, font size, locale).
 * [StateRestorationTester] throws away everything the screen only `remember`ed, while the view
 * model stays, as on a real recreation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h860dp")
class HwDraftsTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val store = ViewModelStore()

    // Cleared once the screen is gone, so that no recomposition creates a real view model.
    @get:Rule val rules: RuleChain = RuleChain
        .outerRule(object : ExternalResource() { override fun after() = store.clear() })
        .around(compose)

    private val xml = """
        <domain type='kvm'>
          <name>vm</name>
          <uuid>11111111-2222-3333-4444-555555555555</uuid>
          <memory unit='KiB'>2097152</memory>
          <os><type arch='x86_64' machine='q35'>hvm</type></os>
          <devices>
            <interface type='network'>
              <mac address='52:54:00:11:22:33'/>
              <source network='default'/>
              <model type='virtio'/>
            </interface>
          </devices>
        </domain>
    """.trimIndent()

    private val host = CommandRunner { command, _ -> ExecResult(0, if ("dumpxml" in command) xml else "", "") }
    private lateinit var vm: ConfigViewModel

    private fun show(page: String, screen: @Composable () -> Unit): StateRestorationTester {
        // Stored under the key the screen looks its view model up by.
        vm = ViewModelProvider(store, viewModelFactory { initializer { ConfigViewModel("vm") { VirshClient(host, "qemu:///system") } } })[
            "cfg-c-vm-$page", ConfigViewModel::class.java,
        ]
        val owner = object : ViewModelStoreOwner { override val viewModelStore = store }
        return StateRestorationTester(compose).also {
            it.setContent { CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { screen() } }
            compose.waitForIdle()
        }
    }

    private fun showDevice() = show("dev:0") { HwPageScreen("c", "vm", "dev:0", onBack = {}) }

    private fun field(text: String) = compose.onNode(hasSetTextAction() and hasText(text, substring = true))

    private fun recreate(tester: StateRestorationTester) {
        tester.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
    }

    @Test fun deviceXmlDraftSurvivesRecreation() {
        val tester = showDevice()
        compose.onNodeWithText("XML").performClick()
        field("52:54:00:11:22:33").performTextReplacement("<interface>edited by hand</interface>")

        recreate(tester)

        field("edited by hand").assertExists()
        compose.onNodeWithText("Apply").assertIsEnabled()
    }

    @Test fun deviceFormDraftSurvivesRecreation() {
        val tester = showDevice()
        field("MAC address").performScrollTo().performTextReplacement("52:54:00:aa:bb:cc")

        recreate(tester)

        field("52:54:00:aa:bb:cc").assertExists()
        compose.onNodeWithText("Apply").assertIsEnabled()
    }

    @Test fun addHardwareTypeAndSizeSurviveRecreation() {
        val tester = show(HwPages.ADD) { AddHardwareScreen("c", "vm", onBack = {}) }
        compose.onNodeWithText("Storage").performClick()
        field("Size (GiB)").performTextReplacement("123")

        recreate(tester)

        compose.onNodeWithText("Add Storage").assertExists()
        field("123").assertExists()
    }

    @Test fun reloadDiscardsStaleDeviceDrafts() {
        showDevice()
        compose.onNodeWithText("XML").performClick()
        field("52:54:00:11:22:33").performTextReplacement("stale")

        vm.reload()
        compose.waitForIdle()

        field("52:54:00:11:22:33").assertExists()
        compose.onNodeWithText("Apply").assertIsNotEnabled()
    }

    @Test fun switchingTabsStillDiscardsTheDraft() {
        showDevice()
        compose.onNodeWithText("XML").performClick()
        field("52:54:00:11:22:33").performTextReplacement("abandoned")

        compose.onNodeWithText("Details").performClick()
        compose.onNodeWithText("XML").performClick()

        field("52:54:00:11:22:33").assertExists()
    }
}
