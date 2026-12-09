package dev.virtmanager.android.ui.components

import android.content.ClipDescription
import androidx.compose.ui.platform.ClipEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClipEntriesTest {
    private fun sensitive(e: ClipEntry) =
        e.clipData.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) ?: false

    @Test fun sensitiveTextIsFlaggedOnApi33() {
        val e = textClip("l", "secret", sensitive = true, sdk = 33)
        assertTrue(sensitive(e))
        assertEquals("secret", e.clipData.getItemAt(0).text.toString())
    }

    @Test fun nonSensitiveTextIsNotFlagged() {
        assertFalse(sensitive(textClip("l", "x", sensitive = false, sdk = 34)))
    }

    @Test fun olderApiIsNotFlagged() {
        assertFalse(sensitive(textClip("l", "x", sensitive = true, sdk = 32)))
    }
}
