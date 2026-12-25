package dev.virtmanager.android.vnc

import android.view.KeyCharacterMap
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
class KeyEventTextTest {
    private fun key(code: Int, meta: Int = 0) = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta)

    @Test fun charactersOfKeyEvents() {
        // The digits row: typed by the console itself, not also by its text field.
        assertEquals("1", Keysyms.textOf(key(KeyEvent.KEYCODE_1)))
        assertEquals("!", Keysyms.textOf(key(KeyEvent.KEYCODE_1, KeyEvent.META_SHIFT_ON)))
        assertEquals("a", Keysyms.textOf(key(KeyEvent.KEYCODE_A)))
        assertEquals(" ", Keysyms.textOf(key(KeyEvent.KEYCODE_SPACE)))
        assertNull(Keysyms.textOf(key(KeyEvent.KEYCODE_SHIFT_LEFT)))
        assertNull(Keysyms.textOf(key(KeyEvent.KEYCODE_DPAD_LEFT)))
    }

    @Test fun newlineAndTabAreText() {
        assertEquals("\n", Keysyms.textOf(key(KeyEvent.KEYCODE_ENTER)))
        assertEquals("\t", Keysyms.textOf(key(KeyEvent.KEYCODE_TAB)))
    }

    @Test @Config(shadows = [FixedCharKeyEvent::class])
    fun deadKeysGiveTheirAccent() {
        FixedCharKeyEvent.char = KeyCharacterMap.COMBINING_ACCENT or 0x02DC
        assertEquals("\u02DC", Keysyms.textOf(key(KeyEvent.KEYCODE_N)))
    }

    @Test @Config(shadows = [FixedCharKeyEvent::class])
    fun controlCharactersAreNoText() {
        FixedCharKeyEvent.char = 0x1b
        assertNull(Keysyms.textOf(key(KeyEvent.KEYCODE_ESCAPE)))
    }

    /** Robolectric's key map has no dead keys or control characters, so the character is set here. */
    @Implements(KeyEvent::class)
    class FixedCharKeyEvent {
        @Implementation fun getUnicodeChar(): Int = char

        companion object {
            var char = 0
        }
    }
}
