package dev.virtmanager.android.data

import android.view.WindowManager
import dev.virtmanager.android.ui.components.withSecureFlag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureWindowTest {
    private val secure = WindowManager.LayoutParams.FLAG_SECURE

    @Test fun blockScreenshotsDefaultsToOn() {
        assertTrue(BLOCK_SCREENSHOTS_DEFAULT)
    }

    @Test fun setsFlagAndKeepsOtherBits() {
        val other = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        assertEquals(other or secure, withSecureFlag(other, true))
        assertEquals(secure, withSecureFlag(secure, true))
    }

    @Test fun clearsFlagAndKeepsOtherBits() {
        val other = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        assertEquals(other, withSecureFlag(other or secure, false))
        assertEquals(0, withSecureFlag(0, false))
    }
}
