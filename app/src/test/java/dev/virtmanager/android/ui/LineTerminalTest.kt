package dev.virtmanager.android.ui

import dev.virtmanager.android.ui.console.LineTerminal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LineTerminalTest {
    @Test fun handlesControlCharactersAndEscapes() {
        val t = LineTerminal()
        t.feed("Booting\r\n\u001b[1;32mOK\u001b[0m done\r\nprogress 10%\rprogress 99%\r\nab\bc\u001b]0;title\u0007\n")
        assertEquals(listOf("Booting", "OK done", "progress 99%", "ac", ""), t.snapshot())
    }

    @Test fun eraseToEndOfLine() {
        val t = LineTerminal()
        t.feed("login: longname\rlogin: \u001b[K")
        assertEquals(listOf("login: "), t.snapshot())
    }

    @Test fun escapeSplitAcrossChunks() {
        val t = LineTerminal()
        t.feed("a\u001b[")
        t.feed("31mb")
        assertEquals(listOf("ab"), t.snapshot())
    }

    @Test fun boundedScrollback() {
        val t = LineTerminal(maxLines = 3)
        t.feed("1\n2\n3\n4\n5")
        assertEquals(listOf("3", "4", "5"), t.snapshot())
    }

    @Test fun outputWithoutNewlinesWraps() {
        val t = LineTerminal(maxLines = 10, maxColumns = 80)
        t.feed("x".repeat(1_000_000))
        val lines = t.snapshot()
        assertEquals(10, lines.size)
        assertTrue(lines.all { it.length <= 80 })
    }

    @Test fun unterminatedEscapeDoesNotHideLaterOutput() {
        val t = LineTerminal()
        t.feed("\u001b]0;title without end" + " ".repeat(300) + "\nlogin: ")
        assertEquals("login: ", t.snapshot().last())
    }

    @Test fun eraseBelowKeepsEarlierLines() {
        for (seq in listOf("\u001b[J", "\u001b[0J")) {
            val t = LineTerminal()
            t.feed("boot\r\nlog\r\nprompt old\rprompt ${seq}")
            assertEquals(listOf("boot", "log", "prompt "), t.snapshot())
        }
    }

    @Test fun eraseScreenClears() {
        for (seq in listOf("\u001b[2J", "\u001b[3J")) {
            val t = LineTerminal()
            t.feed("boot\r\nlog${seq}new")
            assertEquals(listOf("new"), t.snapshot())
        }
    }

    // What `clear` and Ctrl+L send with TERM=vt100, vt220 or linux.
    @Test fun eraseBelowFromHomeClears() {
        for (home in listOf("\u001b[H", "\u001b[1;1H")) {
            val t = LineTerminal()
            t.feed("boot\r\nlog${home}\u001b[Jnew")
            assertEquals(listOf("new"), t.snapshot())
        }
    }

    @Test fun eraseBelowAfterTextOrOtherPositionKeepsEarlierLines() {
        val t = LineTerminal()
        t.feed("boot\r\n\u001b[Ha\u001b[J\u001b[5;1H\u001b[J")
        assertEquals(listOf("boot", "a"), t.snapshot())
    }

    @Test fun eraseAboveKeepsEarlierLines() {
        val t = LineTerminal()
        t.feed("boot\r\nabcdef\rabc\u001b[1J")
        assertEquals(listOf("boot", "    ef"), t.snapshot())
    }

    @Test fun eraseStartOfLine() {
        val t = LineTerminal()
        t.feed("boot\r\nabcdef\rabc\u001b[1K")
        assertEquals(listOf("boot", "    ef"), t.snapshot())
        t.feed("X")
        assertEquals(listOf("boot", "   Xef"), t.snapshot())
    }

    @Test fun eraseStartOfLineBeyondItsEnd() {
        val t = LineTerminal()
        t.feed("ab\u001b[2K\u001b[1K\r\ncd\u001b[1K")
        assertEquals(listOf("", "  "), t.snapshot())
    }

    @Test fun eraseWholeLineKeepsCursorColumn() {
        val t = LineTerminal()
        t.feed("boot\r\nabcdef\rabc\u001b[2K")
        assertEquals(listOf("boot", ""), t.snapshot())
        t.feed("X")
        assertEquals(listOf("boot", "   X"), t.snapshot())
    }

    @Test fun charsetSequencesPrintNothing() {
        for (seq in listOf("\u001b(B", "\u001b)0", "\u001b*B", "\u001b+B", "\u001b#8")) {
            val t = LineTerminal()
            t.feed("a${seq}b")
            assertEquals(listOf("ab"), t.snapshot())
        }
    }

    @Test fun charsetSequenceSplitAcrossChunks() {
        val t = LineTerminal()
        t.feed("a\u001b(")
        t.feed("Bb")
        assertEquals(listOf("ab"), t.snapshot())
    }

    @Test fun overlongCsiDoesNotHideLaterOutput() {
        val t = LineTerminal()
        t.feed("\u001b[" + "1;".repeat(200) + "\nlogin: ")
        assertEquals("login: ", t.snapshot().last())
    }
}
