package dev.linx.app.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnsiTerminalBufferTest {

    @Test
    fun parsesPlainTextAndNewlines() {
        val buf = AnsiTerminalBuffer()
        buf.append("hello\nlinx")
        val snap = buf.snapshot()
        assertEquals(2, snap.size)
        assertEquals("hello", snap[0].plainText())
        assertEquals("linx", snap[1].plainText())
    }

    @Test
    fun parsesAnsiColorAndBold() {
        val buf = AnsiTerminalBuffer()
        buf.append("\u001B[1;36mLINX\u001B[0m ok")
        val line = buf.snapshot()[0]
        assertEquals("LINX ok", line.plainText())
        assertTrue(line.spans[0].bold)
        assertEquals(0xFF22D3EEL, line.spans[0].fgColorArgb)
    }

    @Test
    fun handlesCarriageReturnOverwrite() {
        val buf = AnsiTerminalBuffer()
        buf.append("loading...\rdone  ")
        assertEquals("done  g...", buf.snapshot()[0].plainText())
    }

    @Test
    fun stripsOscTitleAndHandlesClearScreen() {
        val buf = AnsiTerminalBuffer()
        buf.append("old\n\u001B]0;WindowTitle\u0007\u001B[2Jfresh")
        assertEquals(1, buf.snapshot().size)
        assertEquals("fresh", buf.snapshot()[0].plainText())
    }
}
