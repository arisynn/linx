package dev.linx.app.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Vt100GridTerminalTest {

    @Test
    fun rendersCursorPositioningAndTrueColor() {
        val term = Vt100GridTerminal(10, 40)
        term.append("\u001B[2;5H\u001B[38;2;34;211;238mLINX")
        val snap = term.snapshot()
        assertEquals('L', snap.grid[1][4].ch)
        assertEquals('X', snap.grid[1][7].ch)
        assertEquals(0xFF22D3EE.toInt(), snap.grid[1][4].fg)
    }

    @Test
    fun switchesAlternateScreenBufferCleanly() {
        val term = Vt100GridTerminal(8, 20)
        term.append("main-shell")
        term.append("\u001B[?1049h\u001B[1;1HTUI-APP")
        val altSnap = term.snapshot()
        assertTrue(altSnap.inAltScreen)
        assertEquals('T', altSnap.grid[0][0].ch)

        term.append("\u001B[?1049l")
        val mainSnap = term.snapshot()
        assertFalse(mainSnap.inAltScreen)
        assertEquals('m', mainSnap.grid[0][0].ch)
    }

    @Test
    fun scrollsIntoHistoryOnMainScreen() {
        val term = Vt100GridTerminal(6, 20)
        for (i in 1..10) {
            term.append("line-$i\r\n")
        }
        val snap = term.snapshot()
        assertTrue(snap.scrollback.size >= 4)
        assertTrue(term.plainTextAll().contains("line-10"))
    }

    @Test
    fun tracksBracketedPasteAppCursorAndUrls() {
        val term = Vt100GridTerminal(8, 60)
        term.append("\u001B[?2004h\u001B[?1h")
        term.append("\u001B[2;3;4mVisit https://github.com/arisynn/linx now!\u001B[0m")
        val snap = term.snapshot()
        assertTrue(snap.bracketedPaste)
        assertTrue(snap.appCursorKeys)
        assertTrue(snap.grid[0][0].dim)
        assertTrue(snap.grid[0][0].italic)
        assertTrue(snap.grid[0][0].underline)
        assertEquals(listOf("https://github.com/arisynn/linx"), term.extractUrls())
    }
}
