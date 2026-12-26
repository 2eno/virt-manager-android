package dev.virtmanager.android.ui.components

import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.virtmanager.android.VirtManagerApp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = VirtManagerApp::class)
class SecureWindowComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<VirtManagerApp>()

    /** The store outlives a test, so every test starts from the default and leaves it behind. */
    @Before @After fun resetSetting() = setBlock(true)

    private fun setBlock(block: Boolean) = runBlocking { app.repository.setBlockScreenshots(block) }

    private fun Window.isSecure() = attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    private fun waitForSecure(secure: Boolean) =
        compose.waitUntil("FLAG_SECURE is $secure", 10_000) { compose.activity.window.isSecure() == secure }

    @Test fun enteringSetsTheFlagAndLeavingClearsIt() {
        var shown by mutableStateOf(true)
        compose.setContent { if (shown) SecureWindow() }
        waitForSecure(true)
        shown = false
        compose.waitForIdle()
        assertFalse(compose.activity.window.isSecure())
    }

    @Test fun settingOffLeavesTheFlagClear() {
        setBlock(false)
        compose.setContent { SecureWindow() }
        waitForSecure(false)
    }

    @Test fun switchingTheSettingOffAndOnUpdatesTheFlag() {
        compose.setContent { SecureWindow() }
        waitForSecure(true)
        setBlock(false)
        waitForSecure(false)
        setBlock(true)
        waitForSecure(true)
    }

    /** Navigation transitions compose the old and the new screen at the same time. */
    @Test fun theFlagStaysUntilTheLastSecureScreenLeaves() {
        var first by mutableStateOf(true)
        var second by mutableStateOf(true)
        compose.setContent {
            if (first) SecureWindow()
            if (second) SecureWindow()
        }
        waitForSecure(true)
        first = false
        compose.waitForIdle()
        assertTrue(compose.activity.window.isSecure())
        second = false
        compose.waitForIdle()
        assertFalse(compose.activity.window.isSecure())
    }

    private fun showPasswordDialog() =
        compose.setContent { PasswordDialog(title = "Password", message = "admin@host", onConfirm = {}, onDismiss = {}) }

    private fun dialogIsSecure() = ShadowDialog.getLatestDialog().window!!.isSecure()

    @Test fun passwordDialogIsSecure() {
        showPasswordDialog()
        compose.waitForIdle()
        assertTrue(dialogIsSecure())
        assertFalse(compose.activity.window.isSecure())
    }

    @Test fun passwordDialogFollowsTheSetting() {
        setBlock(false)
        showPasswordDialog()
        compose.waitUntil("the dialog allows screenshots", 10_000) { !dialogIsSecure() }
    }
}
