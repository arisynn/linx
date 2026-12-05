package dev.linx.app.terminal

data class StyledSpan(
    val text: String,
    val fgColorArgb: Long = DEFAULT_FG,
    val bold: Boolean = false
) {
    companion object {
        const val DEFAULT_FG: Long = 0xFFE2E8F0L
    }
}

data class TerminalLine(
    val id: Long,
    val spans: List<StyledSpan>
) {
    fun plainText(): String = spans.joinToString(separator = "") { it.text }
}

/**
 * Lightweight ANSI/VT100 terminal line buffer supporting SGR colors (16 + 256),
 * carriage returns, backspace, erase-line/display, and OSC title stripping.
 */
class AnsiTerminalBuffer(
    private val maxLines: Int = 2000
) {
    private val lines = ArrayList<MutableList<StyledSpan>>()
    private val lineIds = ArrayList<Long>()
    private var nextLineId = 1L

    private var cursorRow = 0
    private var cursorCol = 0
    private var currentFg: Long = StyledSpan.DEFAULT_FG
    private var currentBold: Boolean = false

    private enum class ParseState { NORMAL, ESC, CSI, OSC }
    private var state = ParseState.NORMAL
    private val seqBuf = StringBuilder()

    init {
        reset()
    }

    @Synchronized
    fun reset() {
        lines.clear()
        lineIds.clear()
        lines.add(mutableListOf())
        lineIds.add(nextLineId++)
        cursorRow = 0
        cursorCol = 0
        currentFg = StyledSpan.DEFAULT_FG
        currentBold = false
        state = ParseState.NORMAL
        seqBuf.setLength(0)
    }

    @Synchronized
    fun append(chunk: String) {
        for (ch in chunk) {
            when (state) {
                ParseState.NORMAL -> handleNormalChar(ch)
                ParseState.ESC -> handleEscChar(ch)
                ParseState.CSI -> handleCsiChar(ch)
                ParseState.OSC -> handleOscChar(ch)
            }
        }
    }

    @Synchronized
    fun snapshot(): List<TerminalLine> {
        return lines.indices.map { i ->
            TerminalLine(lineIds[i], lines[i].toList())
        }
    }

    @Synchronized
    fun plainTextAll(): String = lines.joinToString("\n") { row ->
        row.joinToString("") { it.text }
    }

    private fun handleNormalChar(ch: Char) {
        when (ch) {
            '\u001B' -> {
                state = ParseState.ESC
                seqBuf.setLength(0)
            }
            '\r' -> cursorCol = 0
            '\n' -> newLine()
            '\b' -> {
                if (cursorCol > 0) cursorCol--
            }
            '\t' -> {
                val spaces = 4 - (cursorCol % 4)
                repeat(spaces) { putChar(' ') }
            }
            '\u0007' -> Unit // BEL
            else -> {
                if (ch.code >= 0x20) {
                    putChar(ch)
                }
            }
        }
    }

    private fun handleEscChar(ch: Char) {
        when (ch) {
            '[' -> {
                state = ParseState.CSI
                seqBuf.setLength(0)
            }
            ']' -> {
                state = ParseState.OSC
                seqBuf.setLength(0)
            }
            '(', ')' -> {
                // Character set designation; ignore next single char by returning to normal
                state = ParseState.NORMAL
            }
            else -> state = ParseState.NORMAL
        }
    }

    private fun handleOscChar(ch: Char) {
        if (ch == '\u0007' || ch == '\\') {
            state = ParseState.NORMAL
        }
    }

    private fun handleCsiChar(ch: Char) {
        if (ch.code in 0x40..0x7E) {
            executeCsi(seqBuf.toString(), ch)
            state = ParseState.NORMAL
        } else {
            seqBuf.append(ch)
        }
    }

    private fun executeCsi(params: String, cmd: Char) {
        val clean = params.removePrefix("?")
        val nums = if (clean.isEmpty()) emptyList() else clean.split(';').map { it.toIntOrNull() ?: 0 }
        when (cmd) {
            'm' -> applySgr(nums)
            'K' -> eraseInLine(nums.firstOrNull() ?: 0)
            'J' -> {
                val mode = nums.firstOrNull() ?: 0
                if (mode == 2 || mode == 3) {
                    reset()
                }
            }
            'G' -> cursorCol = ((nums.firstOrNull() ?: 1) - 1).coerceAtLeast(0)
            'C' -> cursorCol += (nums.firstOrNull() ?: 1).coerceAtLeast(1)
            'D' -> cursorCol = (cursorCol - (nums.firstOrNull() ?: 1).coerceAtLeast(1)).coerceAtLeast(0)
            'H', 'f' -> {
                // Map Home/CUP cleanly onto current line if 1;1 clear wasn't issued
                val col = (nums.getOrNull(1) ?: 1) - 1
                cursorCol = col.coerceAtLeast(0)
            }
            else -> Unit
        }
    }

    private fun applySgr(codes: List<Int>) {
        if (codes.isEmpty()) {
            currentFg = StyledSpan.DEFAULT_FG
            currentBold = false
            return
        }
        var i = 0
        while (i < codes.size) {
            when (val c = codes[i]) {
                0 -> {
                    currentFg = StyledSpan.DEFAULT_FG
                    currentBold = false
                }
                1 -> currentBold = true
                22 -> currentBold = false
                39 -> currentFg = StyledSpan.DEFAULT_FG
                in 30..37 -> currentFg = ANSI_STANDARD[c - 30]
                in 90..97 -> currentFg = ANSI_BRIGHT[c - 90]
                38 -> {
                    if (i + 2 < codes.size && codes[i + 1] == 5) {
                        currentFg = ansi256ToArgb(codes[i + 2])
                        i += 2
                    } else if (i + 4 < codes.size && codes[i + 1] == 2) {
                        val r = codes[i + 2].coerceIn(0, 255)
                        val g = codes[i + 3].coerceIn(0, 255)
                        val b = codes[i + 4].coerceIn(0, 255)
                        currentFg = (0xFFL shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
                        i += 4
                    }
                }
            }
            i++
        }
    }

    private fun eraseInLine(mode: Int) {
        val row = lines[cursorRow]
        val plain = row.joinToString("") { it.text }
        when (mode) {
            0 -> {
                if (cursorCol <= 0) {
                    row.clear()
                } else if (cursorCol < plain.length) {
                    trimRowToLength(row, cursorCol)
                }
            }
            2 -> row.clear()
        }
    }

    private fun trimRowToLength(row: MutableList<StyledSpan>, targetLen: Int) {
        var remaining = targetLen
        val kept = mutableListOf<StyledSpan>()
        for (span in row) {
            if (remaining <= 0) break
            if (span.text.length <= remaining) {
                kept.add(span)
                remaining -= span.text.length
            } else {
                kept.add(span.copy(text = span.text.substring(0, remaining)))
                remaining = 0
            }
        }
        row.clear()
        row.addAll(kept)
    }

    private fun newLine() {
        cursorCol = 0
        lines.add(mutableListOf())
        lineIds.add(nextLineId++)
        if (lines.size > maxLines) {
            lines.removeAt(0)
            lineIds.removeAt(0)
        }
        cursorRow = lines.lastIndex
    }

    private fun putChar(ch: Char) {
        val row = lines[cursorRow]
        val currentLen = row.sumOf { it.text.length }

        if (cursorCol < currentLen) {
            // Overwrite character at cursorCol
            val chars = CharArray(currentLen)
            val fgs = LongArray(currentLen)
            val bolds = BooleanArray(currentLen)
            var idx = 0
            for (span in row) {
                for (c in span.text) {
                    chars[idx] = c
                    fgs[idx] = span.fgColorArgb
                    bolds[idx] = span.bold
                    idx++
                }
            }
            chars[cursorCol] = ch
            fgs[cursorCol] = currentFg
            bolds[cursorCol] = currentBold
            rebuildRow(row, chars, fgs, bolds)
            cursorCol++
            return
        }

        if (cursorCol > currentLen) {
            val pad = " ".repeat(cursorCol - currentLen)
            appendSpan(row, pad, StyledSpan.DEFAULT_FG, false)
        }
        appendSpan(row, ch.toString(), currentFg, currentBold)
        cursorCol++
    }

    private fun appendSpan(row: MutableList<StyledSpan>, text: String, fg: Long, bold: Boolean) {
        val last = row.lastOrNull()
        if (last != null && last.fgColorArgb == fg && last.bold == bold) {
            row[row.lastIndex] = last.copy(text = last.text + text)
        } else {
            row.add(StyledSpan(text, fg, bold))
        }
    }

    private fun rebuildRow(
        row: MutableList<StyledSpan>,
        chars: CharArray,
        fgs: LongArray,
        bolds: BooleanArray
    ) {
        row.clear()
        if (chars.isEmpty()) return
        var start = 0
        for (i in 1..chars.size) {
            val boundary = i == chars.size || fgs[i] != fgs[start] || bolds[i] != bolds[start]
            if (boundary) {
                row.add(StyledSpan(String(chars, start, i - start), fgs[start], bolds[start]))
                start = i
            }
        }
    }

    companion object {
        private val ANSI_STANDARD = longArrayOf(
            0xFF475569L, // black (slate)
            0xFFF43F5EL, // red
            0xFF34D399L, // green
            0xFFFBBF24L, // yellow
            0xFF38BDF8L, // blue
            0xFFC084FCL, // magenta
            0xFF22D3EEL, // cyan
            0xFFE2E8F0L  // white
        )

        private val ANSI_BRIGHT = longArrayOf(
            0xFF64748BL,
            0xFFFB7185L,
            0xFF6EE7B7L,
            0xFFFDE047L,
            0xFF7DD3FCL,
            0xFFD8B4FEL,
            0xFF67E8F9L,
            0xFFFFFFFFL
        )

        private fun ansi256ToArgb(code: Int): Long {
            val idx = code.coerceIn(0, 255)
            return when {
                idx < 8 -> ANSI_STANDARD[idx]
                idx < 16 -> ANSI_BRIGHT[idx - 8]
                idx < 232 -> {
                    val v = idx - 16
                    val r = (v / 36) * 51
                    val g = ((v % 36) / 6) * 51
                    val b = (v % 6) * 51
                    (0xFFL shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
                }
                else -> {
                    val gray = 8 + (idx - 232) * 10
                    (0xFFL shl 24) or (gray.toLong() shl 16) or (gray.toLong() shl 8) or gray.toLong()
                }
            }
        }
    }
}
