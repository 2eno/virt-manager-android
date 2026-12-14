package dev.virtmanager.android.vnc

import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.os.Build
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class KeysymsTest {

    @Test fun functionKeys() {
        assertEquals(0xffbe, Keysyms.F1)
        assertEquals(0xffbe, Keysyms.function(1))
        assertEquals(0xffbf, Keysyms.function(2))
        assertEquals(0xffc9, Keysyms.function(12))
    }

    @Test fun forChar_printable() {
        assertEquals('a'.code, Keysyms.forChar('a'))
        assertEquals('A'.code, Keysyms.forChar('A'))
        assertEquals('0'.code, Keysyms.forChar('0'))
    }

    @Test fun forChar_special() {
        assertEquals(Keysyms.RETURN, Keysyms.forChar('\n'))
        assertEquals(Keysyms.TAB, Keysyms.forChar('\t'))
    }

    @Test fun forChar_unicode() {
        // Unicode char > 0xFF goes into the 0x01xxxxxx range
        val ks = Keysyms.forChar('☃')
        assertEquals(0x01002603, ks)
    }

    @Test fun ascii_normalizesTilde() {
        assertEquals('~', Keysyms.ascii('˜'))  // combining tilde
        assertEquals('~', Keysyms.ascii('̃'))  // combining tilde mark
        assertEquals('~', Keysyms.ascii('∼'))  // tilde operator
    }

    @Test fun ascii_normalizesQuotes() {
        assertEquals('\'', Keysyms.ascii('‘')) // left single quote
        assertEquals('"', Keysyms.ascii('“'))  // left double quote
    }

    @Test fun ascii_normalizesDashes() {
        assertEquals('-', Keysyms.ascii('‐'))  // hyphen
        assertEquals('-', Keysyms.ascii('–'))  // en dash
        assertEquals('-', Keysyms.ascii('—'))  // em dash
        assertEquals('-', Keysyms.ascii('−'))  // minus
    }

    @Test fun ascii_normalizesFullwidth() {
        assertEquals('a', Keysyms.ascii('ａ'))
        assertEquals('A', Keysyms.ascii('Ａ'))
        assertEquals('9', Keysyms.ascii('９'))
    }

    @Test fun ascii_identity() {
        assertEquals('z', Keysyms.ascii('z'))
        assertEquals('1', Keysyms.ascii('1'))
        assertEquals('\n', Keysyms.ascii('\n'))
    }

    @Test fun needsShift_letters() {
        assertTrue(Keysyms.needsShift('A'.code))
        assertTrue(Keysyms.needsShift('Z'.code))
        assertFalse(Keysyms.needsShift('a'.code))
        assertFalse(Keysyms.needsShift('z'.code))
    }

    @Test fun needsShift_symbols() {
        assertTrue(Keysyms.needsShift('~'.code))
        assertTrue(Keysyms.needsShift('!'.code))
        assertTrue(Keysyms.needsShift('@'.code))
        assertTrue(Keysyms.needsShift('#'.code))
        assertTrue(Keysyms.needsShift('$'.code))
        assertTrue(Keysyms.needsShift('%'.code))
        assertTrue(Keysyms.needsShift('^'.code))
        assertTrue(Keysyms.needsShift('&'.code))
        assertTrue(Keysyms.needsShift('*'.code))
        assertTrue(Keysyms.needsShift('('.code))
        assertTrue(Keysyms.needsShift(')'.code))
        assertTrue(Keysyms.needsShift('_'.code))
        assertTrue(Keysyms.needsShift('+'.code))
        assertTrue(Keysyms.needsShift('{'.code))
        assertTrue(Keysyms.needsShift('}'.code))
        assertTrue(Keysyms.needsShift('|'.code))
        assertTrue(Keysyms.needsShift(':'.code))
        assertTrue(Keysyms.needsShift('"'.code))
        assertTrue(Keysyms.needsShift('<'.code))
        assertTrue(Keysyms.needsShift('>'.code))
        assertFalse(Keysyms.needsShift('1'.code))
        assertFalse(Keysyms.needsShift('a'.code))
    }

    @Test fun combo_addsShift() {
        // No modifiers → [SHIFT_L, keysym]
        val combo = Keysyms.combo(emptyList(), '!'.code)
        assertEquals(2, combo.size)
        assertEquals(Keysyms.SHIFT_L, combo[0])
        assertEquals('!'.code, combo[1])
    }

    @Test fun combo_withExistingModifiers() {
        // Already has Shift
        val combo = Keysyms.combo(listOf(Keysyms.SHIFT_L), 'A'.code)
        assertEquals(2, combo.size)
        assertEquals(Keysyms.SHIFT_L, combo[0])
        assertEquals('A'.code, combo[1])
    }

    @Test fun combo_withCtrl() {
        // Has Ctrl, adds Shift
        val combo = Keysyms.combo(listOf(Keysyms.CONTROL_L), '!'.code)
        assertEquals(3, combo.size)
        assertEquals(Keysyms.CONTROL_L, combo[0])
        assertEquals(Keysyms.SHIFT_L, combo[1])
        assertEquals('!'.code, combo[2])
    }

    @Test fun constantKeysyms() {
        assertEquals(0xff08, Keysyms.BACKSPACE)
        assertEquals(0xff09, Keysyms.TAB)
        assertEquals(0xff0d, Keysyms.RETURN)
        assertEquals(0xff1b, Keysyms.ESCAPE)
        assertEquals(0xff63, Keysyms.INSERT)
        assertEquals(0xffff, Keysyms.DELETE)
        assertEquals(0xff50, Keysyms.HOME)
        assertEquals(0xff57, Keysyms.END)
        assertEquals(0xff55, Keysyms.PAGE_UP)
        assertEquals(0xff56, Keysyms.PAGE_DOWN)
        assertEquals(0xff51, Keysyms.LEFT)
        assertEquals(0xff52, Keysyms.UP)
        assertEquals(0xff53, Keysyms.RIGHT)
        assertEquals(0xff54, Keysyms.DOWN)
        assertEquals(0xffe1, Keysyms.SHIFT_L)
        assertEquals(0xffe3, Keysyms.CONTROL_L)
        assertEquals(0xffe9, Keysyms.ALT_L)
        assertEquals(0xffeb, Keysyms.SUPER_L)
    }

    @Test fun forAndroidKey_commonKeys() {
        assertEquals(Keysyms.BACKSPACE, Keysyms.forAndroidKey(KeyEvent.KEYCODE_DEL))
        assertEquals(Keysyms.DELETE, Keysyms.forAndroidKey(KeyEvent.KEYCODE_FORWARD_DEL))
        assertEquals(Keysyms.TAB, Keysyms.forAndroidKey(KeyEvent.KEYCODE_TAB))
        assertEquals(Keysyms.RETURN, Keysyms.forAndroidKey(KeyEvent.KEYCODE_ENTER))
        assertEquals(Keysyms.RETURN, Keysyms.forAndroidKey(KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertEquals(Keysyms.ESCAPE, Keysyms.forAndroidKey(KeyEvent.KEYCODE_ESCAPE))
        assertEquals(Keysyms.LEFT, Keysyms.forAndroidKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(Keysyms.UP, Keysyms.forAndroidKey(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(Keysyms.RIGHT, Keysyms.forAndroidKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(Keysyms.DOWN, Keysyms.forAndroidKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(Keysyms.HOME, Keysyms.forAndroidKey(KeyEvent.KEYCODE_MOVE_HOME))
        assertEquals(Keysyms.END, Keysyms.forAndroidKey(KeyEvent.KEYCODE_MOVE_END))
        assertEquals(Keysyms.PAGE_UP, Keysyms.forAndroidKey(KeyEvent.KEYCODE_PAGE_UP))
        assertEquals(Keysyms.PAGE_DOWN, Keysyms.forAndroidKey(KeyEvent.KEYCODE_PAGE_DOWN))
        assertEquals(Keysyms.INSERT, Keysyms.forAndroidKey(KeyEvent.KEYCODE_INSERT))
        assertEquals(Keysyms.SHIFT_L, Keysyms.forAndroidKey(KeyEvent.KEYCODE_SHIFT_LEFT))
        assertEquals(Keysyms.SHIFT_L, Keysyms.forAndroidKey(KeyEvent.KEYCODE_SHIFT_RIGHT))
        assertEquals(Keysyms.CONTROL_L, Keysyms.forAndroidKey(KeyEvent.KEYCODE_CTRL_LEFT))
        assertEquals(Keysyms.ALT_L, Keysyms.forAndroidKey(KeyEvent.KEYCODE_ALT_LEFT))
        assertEquals(Keysyms.SUPER_L, Keysyms.forAndroidKey(KeyEvent.KEYCODE_META_LEFT))
    }

    @Test fun forAndroidKey_functionKeys() {
        assertEquals(Keysyms.F1, Keysyms.forAndroidKey(KeyEvent.KEYCODE_F1))
        assertEquals(Keysyms.function(6), Keysyms.forAndroidKey(KeyEvent.KEYCODE_F6))
        assertEquals(Keysyms.function(12), Keysyms.forAndroidKey(KeyEvent.KEYCODE_F12))
    }

    @Test fun forAndroidKey_unknownReturnsNull() {
        assertNull(Keysyms.forAndroidKey(KeyEvent.KEYCODE_UNKNOWN))
        assertNull(Keysyms.forAndroidKey(KeyEvent.KEYCODE_A))
    }
}
