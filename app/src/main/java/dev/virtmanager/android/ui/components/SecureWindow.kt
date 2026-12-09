package dev.virtmanager.android.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import dev.virtmanager.android.data.BLOCK_SCREENSHOTS_DEFAULT
import dev.virtmanager.android.ui.app

/** Window flags with FLAG_SECURE set or cleared; all other bits are left untouched. */
fun withSecureFlag(flags: Int, secure: Boolean): Int =
    if (secure) flags or WindowManager.LayoutParams.FLAG_SECURE
    else flags and WindowManager.LayoutParams.FLAG_SECURE.inv()

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Keeps FLAG_SECURE on the activity window while this composable is in the composition and the
 * "Block screenshots" setting is on. The flag is cleared again when leaving or when the setting is off.
 */
@Composable
fun SecureWindow() {
    val app = app()
    val block by app.repository.blockScreenshots.collectAsState(initial = BLOCK_SCREENSHOTS_DEFAULT)
    val window = LocalContext.current.findActivity()?.window
    DisposableEffect(window, block) {
        fun apply(secure: Boolean) {
            window?.let { w -> w.attributes = w.attributes.also { it.flags = withSecureFlag(it.flags, secure) } }
        }
        if (block) apply(true)
        onDispose { if (block) apply(false) }
    }
}
