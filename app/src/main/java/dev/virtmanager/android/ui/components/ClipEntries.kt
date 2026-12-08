package dev.virtmanager.android.ui.components

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.ui.platform.ClipEntry

/**
 * Plain-text clip. With [sensitive] (guest/VNC text, passwords) Android 13+ hides the content from
 * the clipboard preview; older versions have no such flag.
 */
@SuppressLint("InlinedApi") // the constant is inlined at compile time; the sdk check guards its use
fun textClip(label: String, text: String, sensitive: Boolean, sdk: Int = Build.VERSION.SDK_INT): ClipEntry {
    val clip = ClipData.newPlainText(label, text)
    if (sensitive && sdk >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    return ClipEntry(clip)
}
