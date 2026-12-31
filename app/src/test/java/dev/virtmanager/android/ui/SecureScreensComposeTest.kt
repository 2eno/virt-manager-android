package dev.virtmanager.android.ui

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.ui.console.SerialConsoleScreen
import dev.virtmanager.android.ui.hw.AddHardwareScreen
import dev.virtmanager.android.ui.hw.HwPageScreen
import dev.virtmanager.android.ui.vm.XmlEditorScreen
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The screens that show secrets hold FLAG_SECURE. The connection does not exist, so nothing is
 * loaded; the flag must not depend on that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = VirtManagerApp::class)
class SecureScreensComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<VirtManagerApp>()

    /** The store outlives a test, so every test starts from the default and leaves it behind. */
    @Before @After fun resetSetting() = setBlock(true)

    private fun setBlock(block: Boolean) = runBlocking { app.repository.setBlockScreenshots(block) }

    private fun isSecure() =
        compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    private fun waitForSecure(secure: Boolean) =
        compose.waitUntil("FLAG_SECURE is $secure", 10_000) { isSecure() == secure }

    private fun assertSecureWhileShown(screen: @Composable () -> Unit) {
        var shown by mutableStateOf(true)
        compose.setContent { if (shown) screen() }
        waitForSecure(true)
        shown = false
        compose.waitForIdle()
        assertFalse(isSecure())
    }

    private fun assertNotSecureWithSettingOff(screen: @Composable () -> Unit) {
        setBlock(false)
        compose.setContent { screen() }
        waitForSecure(false)
    }

    private val xmlEditor: @Composable () -> Unit = { XmlEditorScreen("none", "vm", onDone = {}) }
    private val serialConsole: @Composable () -> Unit = { SerialConsoleScreen("none", "vm", onBack = {}) }
    private val hwPage: @Composable () -> Unit = { HwPageScreen("none", "vm", "overview", onBack = {}) }
    private val addHardware: @Composable () -> Unit = { AddHardwareScreen("none", "vm", onBack = {}) }

    @Test fun xmlEditorIsSecureWhileShown() = assertSecureWhileShown(xmlEditor)

    @Test fun xmlEditorFollowsTheSetting() = assertNotSecureWithSettingOff(xmlEditor)

    @Test fun serialConsoleIsSecureWhileShown() = assertSecureWhileShown(serialConsole)

    @Test fun serialConsoleFollowsTheSetting() = assertNotSecureWithSettingOff(serialConsole)

    @Test fun devicePageIsSecureWhileShown() = assertSecureWhileShown(hwPage)

    @Test fun devicePageFollowsTheSetting() = assertNotSecureWithSettingOff(hwPage)

    @Test fun addHardwareIsSecureWhileShown() = assertSecureWhileShown(addHardware)

    @Test fun addHardwareFollowsTheSetting() = assertNotSecureWithSettingOff(addHardware)
}
