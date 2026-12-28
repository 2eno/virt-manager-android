package dev.virtmanager.android.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import dev.virtmanager.android.data.BLOCK_SCREENSHOTS_DEFAULT
import dev.virtmanager.android.ui.app
import java.util.WeakHashMap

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
 * How many [SecureWindow]s currently want FLAG_SECURE on a window. Navigation transitions compose
 * two screens at once, so the one leaving must not clear the flag the other one needs.
 */
private val holders = WeakHashMap<Window, Int>()

private fun Window.holdSecureFlag(delta: Int) {
    val count = (holders[this] ?: 0) + delta
    holders[this] = count
    attributes = attributes.also { it.flags = withSecureFlag(it.flags, count > 0) }
}

/** The "Block screenshots" setting; the default until it is loaded. */
@Composable
fun blockScreenshots(): Boolean {
    val app = app()
    val block by app.repository.blockScreenshots.collectAsState(initial = BLOCK_SCREENSHOTS_DEFAULT)
    return block
}

/**
 * Keeps FLAG_SECURE on the activity window while this composable is in the composition and the
 * "Block screenshots" setting is on. The flag is cleared again when leaving or when the setting is off.
 */
@Composable
fun SecureWindow() {
    // A plain value, not a delegated State: onDispose has to see what the effect started with.
    val block = blockScreenshots()
    val window = LocalContext.current.findActivity()?.window
    DisposableEffect(window, block) {
        if (block) window?.holdSecureFlag(1)
        onDispose { if (block) window?.holdSecureFlag(-1) }
    }
}
