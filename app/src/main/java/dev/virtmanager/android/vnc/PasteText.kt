package dev.virtmanager.android.vnc

import kotlinx.coroutines.delay

/** Turns pasted text into key presses, so that it works in any guest, e.g. at a login prompt. */

/** The most characters pasted at once. */
const val PASTE_LIMIT = 4096

sealed interface PastePlan {
    /** Over [PASTE_LIMIT]: nothing is typed, as half a command or password would be worse. */
    data class TooLong(val characters: Int) : PastePlan

    class Keys(
        /** The keys to press together for each character typed, as [Keysyms.combo] gives them. */
        val combos: List<IntArray>,
        /** Characters of the text, a CRLF counting as one. */
        val characters: Int,
        /** Characters left out because a US keyboard can't type them. */
        val skipped: Int,
        /** Whether typing the text presses Enter. */
        val multiline: Boolean,
    ) : PastePlan
}

fun planPaste(text: String): PastePlan {
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    val characters = normalized.codePointCount(0, normalized.length)
    if (characters > PASTE_LIMIT) return PastePlan.TooLong(characters)
    val combos = normalized.filter(::typeable).map { Keysyms.combo(emptyList(), Keysyms.forChar(it)) }
    return PastePlan.Keys(combos, characters, characters - combos.size, '\n' in normalized)
}

// Combining marks belong to the letter before them; Keysyms.ascii reads some as dead keys.
private fun typeable(c: Char) =
    c == '\n' || c == '\t' || (c !in '\u0300'..'\u036F' && Keysyms.ascii(c) in ' '..'~')

/**
 * Types [combos], pausing after each so that the guest's keyboard buffer keeps up: an emulated
 * USB keyboard holds 16 key events and hands the guest one about every 10 ms. Returns false if
 * the client was closed or lost its connection before all were sent.
 */
suspend fun RfbClient.typeKeys(combos: List<IntArray>, millisPerEvent: Long = 10): Boolean {
    for (combo in combos) {
        if (!isOpen) return false
        sendCombo(*combo)
        delay(combo.size * 2 * millisPerEvent) // a press and a release per key
    }
    return isOpen
}
