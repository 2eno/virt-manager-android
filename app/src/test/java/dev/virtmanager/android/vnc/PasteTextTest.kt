package dev.virtmanager.android.vnc

import org.junit.Assert.assertEquals
import org.junit.Test

class PasteTextTest {

    private fun plan(text: String) = planPaste(text) as PastePlan.Keys

    private fun keys(text: String) = plan(text).combos.map { it.toList() }

    private val shift = Keysyms.SHIFT_L

    @Test fun upperCaseAndShiftedSymbolsPressShift() {
        assertEquals(
            listOf(listOf('a'.code), listOf(shift, 'B'.code), listOf(shift, '!'.code), listOf('1'.code)),
            keys("aB!1"),
        )
    }

    @Test fun tabAndEveryKindOfLineBreakAreOneKeyEach() {
        val plan = plan("\ta\nb\r\nc\rd")
        val enter = listOf(Keysyms.RETURN)
        assertEquals(
            listOf(
                listOf(Keysyms.TAB), listOf('a'.code), enter, listOf('b'.code), enter,
                listOf('c'.code), enter, listOf('d'.code),
            ),
            plan.combos.map { it.toList() },
        )
        assertEquals(8, plan.characters)
        assertEquals(true, plan.multiline)
        assertEquals(0, plan.skipped)
    }

    @Test fun lookAlikesBecomeTheCharacterAUsKeyboardHas() {
        assertEquals(listOf(listOf(shift, '"'.code), listOf('-'.code)), keys("\u201C\u2013"))
        assertEquals(false, plan("abc").multiline)
    }

    @Test fun charactersAUsKeyboardCannotTypeAreSkippedAndCounted() {
        // An umlaut, a euro sign, an emoji (two UTF-16 units, one character), a control
        // character and a combining tilde, which must not be typed as "~".
        val plan = plan("aä€\uD83D\uDE00\u0007n\u0303")
        assertEquals(listOf(listOf('a'.code), listOf('n'.code)), plan.combos.map { it.toList() })
        assertEquals(5, plan.skipped)
        assertEquals(7, plan.characters)
    }

    @Test fun textUpToTheLimitIsAccepted() {
        assertEquals(PASTE_LIMIT, plan("x".repeat(PASTE_LIMIT)).combos.size)
        // CRLF is one character.
        assertEquals(PASTE_LIMIT, plan("\r\n".repeat(PASTE_LIMIT)).characters)
    }

    @Test fun textOverTheLimitIsRefusedAsAWhole() {
        assertEquals(PastePlan.TooLong(PASTE_LIMIT + 1), planPaste("x".repeat(PASTE_LIMIT + 1)))
    }
}
