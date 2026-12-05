package dev.linx.app.terminal

/**
 * Full 2D VT100 / Xterm-256color / 24-bit TrueColor Terminal Emulator Engine.
 * Supports alternate screen buffer (?1049h/?1049l), DECSTBM scroll regions,
 * full cursor addressing, SGR foreground/background/inverse/bold, and 2000-line scrollback.
 * Designed for interactive full-screen TUIs (agy, nano, htop, vim, bash).
 */
class Vt100GridTerminal(
    initialRows: Int = 32,
    initialCols: Int = 80,
    private val maxScrollback: Int = 2000
) {
    data class Cell(
        var ch: Char = ' ',
        var fg: Int = DEFAULT_FG,
        var bg: Int = DEFAULT_BG,
        var bold: Boolean = false,
        var inverse: Boolean = false,
        var dim: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false
    ) {
        fun reset(fgColor: Int = DEFAULT_FG, bgColor: Int = DEFAULT_BG) {
            ch = ' '
            fg = fgColor
            bg = bgColor
            bold = false
            inverse = false
            dim = false
            italic = false
            underline = false
        }

        fun copyFrom(other: Cell) {
            ch = other.ch
            fg = other.fg
            bg = other.bg
            bold = other.bold
            inverse = other.inverse
            dim = other.dim
            italic = other.italic
            underline = other.underline
        }
    }

    data class Snapshot(
        val rows: Int,
        val cols: Int,
        val grid: Array<Array<Cell>>,
        val scrollback: List<Array<Cell>>,
        val cursorRow: Int,
        val cursorCol: Int,
        val cursorVisible: Boolean,
        val inAltScreen: Boolean,
        val bracketedPaste: Boolean = false,
        val appCursorKeys: Boolean = false,
        val revision: Long
    )

    var rows: Int = initialRows.coerceAtLeast(6)
        private set
    var cols: Int = initialCols.coerceAtLeast(20)
        private set

    private var screen: Array<Array<Cell>> = createGrid(rows, cols)
    private var savedMainScreen: Array<Array<Cell>>? = null
    private val scrollback = ArrayDeque<Array<Cell>>()

    private var cursorRow = 0
    private var cursorCol = 0
    private var savedCursorRow = 0
    private var savedCursorCol = 0
    private var altSavedCursorRow = 0
    private var altSavedCursorCol = 0

    private var scrollTop = 0
    private var scrollBottom = rows - 1
    private var cursorVisible = true
    private var inAltScreen = false
    private var bracketedPaste = false
    private var appCursorKeys = false
    private var pendingWrap = false

    private var curFg: Int = DEFAULT_FG
    private var curBg: Int = DEFAULT_BG
    private var curBold: Boolean = false
    private var curInverse: Boolean = false
    private var curDim: Boolean = false
    private var curItalic: Boolean = false
    private var curUnderline: Boolean = false

    private enum class ParseState { NORMAL, ESC, CSI, OSC, CHARSET }
    private var state = ParseState.NORMAL
    private val seqBuf = StringBuilder()
    private var revision = 0L

    @Synchronized
    fun reset() {
        inAltScreen = false
        bracketedPaste = false
        appCursorKeys = false
        savedMainScreen = null
        scrollback.clear()
        screen = createGrid(rows, cols)
        cursorRow = 0
        cursorCol = 0
        scrollTop = 0
        scrollBottom = rows - 1
        cursorVisible = true
        pendingWrap = false
        resetAttrs()
        state = ParseState.NORMAL
        seqBuf.setLength(0)
        revision++
    }

    @Synchronized
    fun resize(newRows: Int, newCols: Int) {
        val r = newRows.coerceIn(6, 200)
        val c = newCols.coerceIn(20, 300)
        if (r == rows && c == cols) return

        val next = createGrid(r, c)
        val copyRows = minOf(rows, r)
        val copyCols = minOf(cols, c)
        for (y in 0 until copyRows) {
            for (x in 0 until copyCols) {
                next[y][x].copyFrom(screen[y][x])
            }
        }
        screen = next
        rows = r
        cols = c
        scrollTop = 0
        scrollBottom = rows - 1
        cursorRow = cursorRow.coerceIn(0, rows - 1)
        cursorCol = cursorCol.coerceIn(0, cols - 1)
        pendingWrap = false
        revision++
    }

    @Synchronized
    fun append(chunk: String) {
        for (ch in chunk) {
            when (state) {
                ParseState.NORMAL -> handleNormal(ch)
                ParseState.ESC -> handleEsc(ch)
                ParseState.CSI -> handleCsi(ch)
                ParseState.OSC -> handleOsc(ch)
                ParseState.CHARSET -> state = ParseState.NORMAL
            }
        }
        revision++
    }

    @Synchronized
    fun snapshot(): Snapshot {
        val gridCopy = Array(rows) { y ->
            Array(cols) { x ->
                val c = screen[y][x]
                Cell(c.ch, c.fg, c.bg, c.bold, c.inverse, c.dim, c.italic, c.underline)
            }
        }
        // Archived scrollback lines are immutable once pushed, so shallow list copy avoids 160k+ Cell allocations per frame!
        val sbCopy = ArrayList<Array<Cell>>(scrollback)
        return Snapshot(
            rows = rows,
            cols = cols,
            grid = gridCopy,
            scrollback = sbCopy,
            cursorRow = cursorRow,
            cursorCol = cursorCol,
            cursorVisible = cursorVisible,
            inAltScreen = inAltScreen,
            bracketedPaste = bracketedPaste,
            appCursorKeys = appCursorKeys,
            revision = revision
        )
    }

    @Synchronized
    fun extractUrls(): List<String> {
        val text = plainTextAll()
        val regex = Regex("""https?://[^\s"'<>)\]]+""")
        return regex.findAll(text).map { it.value.trimEnd('.', ',', ';', ':') }.distinct().toList()
    }

    @Synchronized
    fun plainTextAll(): String {
        val sb = StringBuilder()
        if (!inAltScreen) {
            for (line in scrollback) {
                sb.append(rowToString(line)).append('\n')
            }
        }
        for (y in 0 until rows) {
            sb.append(rowToString(screen[y]))
            if (y < rows - 1) sb.append('\n')
        }
        return sb.toString().trimEnd()
    }

    private fun rowToString(row: Array<Cell>): String {
        var lastNonSpace = -1
        for (i in row.indices) {
            if (row[i].ch != ' ') lastNonSpace = i
        }
        if (lastNonSpace < 0) return ""
        val chars = CharArray(lastNonSpace + 1) { row[it].ch }
        return String(chars)
    }

    private fun handleNormal(ch: Char) {
        when (ch) {
            '\u001B' -> {
                state = ParseState.ESC
                seqBuf.setLength(0)
            }
            '\r' -> {
                cursorCol = 0
                pendingWrap = false
            }
            '\n', '\u000B', '\u000C' -> {
                pendingWrap = false
                lineFeed()
            }
            '\b' -> {
                pendingWrap = false
                if (cursorCol > 0) cursorCol--
            }
            '\t' -> {
                pendingWrap = false
                val nextTab = ((cursorCol / 8) + 1) * 8
                cursorCol = nextTab.coerceAtMost(cols - 1)
            }
            '\u0007' -> Unit // BEL
            else -> {
                if (ch.code >= 0x20) {
                    putPrintable(ch)
                }
            }
        }
    }

    private fun handleEsc(ch: Char) {
        when (ch) {
            '[' -> {
                state = ParseState.CSI
                seqBuf.setLength(0)
            }
            ']' -> {
                state = ParseState.OSC
                seqBuf.setLength(0)
            }
            '(', ')', '*', '+' -> state = ParseState.CHARSET
            '7' -> {
                savedCursorRow = cursorRow
                savedCursorCol = cursorCol
                state = ParseState.NORMAL
            }
            '8' -> {
                cursorRow = savedCursorRow.coerceIn(0, rows - 1)
                cursorCol = savedCursorCol.coerceIn(0, cols - 1)
                pendingWrap = false
                state = ParseState.NORMAL
            }
            'M' -> { // Reverse index
                pendingWrap = false
                if (cursorRow == scrollTop) {
                    scrollDown(scrollTop, scrollBottom, 1)
                } else if (cursorRow > 0) {
                    cursorRow--
                }
                state = ParseState.NORMAL
            }
            'D' -> {
                pendingWrap = false
                lineFeed()
                state = ParseState.NORMAL
            }
            'E' -> {
                pendingWrap = false
                cursorCol = 0
                lineFeed()
                state = ParseState.NORMAL
            }
            'c' -> {
                reset()
                state = ParseState.NORMAL
            }
            else -> state = ParseState.NORMAL
        }
    }

    private fun handleOsc(ch: Char) {
        if (ch == '\u0007' || ch == '\\') {
            state = ParseState.NORMAL
        }
    }

    private fun handleCsi(ch: Char) {
        if (ch.code in 0x40..0x7E) {
            executeCsi(seqBuf.toString(), ch)
            state = ParseState.NORMAL
        } else {
            seqBuf.append(ch)
        }
    }

    private fun executeCsi(rawParams: String, cmd: Char) {
        val isPrivate = rawParams.startsWith("?")
        val clean = rawParams.removePrefix("?").removePrefix(">").removePrefix("!")
        val nums = if (clean.isEmpty()) emptyList() else clean.split(';').map { it.toIntOrNull() ?: 0 }

        fun p1(default: Int = 1): Int = (nums.getOrNull(0) ?: 0).let { if (it <= 0) default else it }
        fun p2(default: Int = 1): Int = (nums.getOrNull(1) ?: 0).let { if (it <= 0) default else it }

        if (isPrivate) {
            when (cmd) {
                'h' -> nums.forEach { setPrivateMode(it, true) }
                'l' -> nums.forEach { setPrivateMode(it, false) }
            }
            return
        }

        when (cmd) {
            'm' -> applySgr(nums)
            'H', 'f' -> {
                cursorRow = (p1(1) - 1).coerceIn(0, rows - 1)
                cursorCol = (p2(1) - 1).coerceIn(0, cols - 1)
                pendingWrap = false
            }
            'A' -> {
                cursorRow = (cursorRow - p1(1)).coerceAtLeast(scrollTop)
                pendingWrap = false
            }
            'B' -> {
                cursorRow = (cursorRow + p1(1)).coerceAtMost(scrollBottom)
                pendingWrap = false
            }
            'C' -> {
                cursorCol = (cursorCol + p1(1)).coerceAtMost(cols - 1)
                pendingWrap = false
            }
            'D' -> {
                cursorCol = (cursorCol - p1(1)).coerceAtLeast(0)
                pendingWrap = false
            }
            'E' -> {
                cursorRow = (cursorRow + p1(1)).coerceAtMost(scrollBottom)
                cursorCol = 0
                pendingWrap = false
            }
            'F' -> {
                cursorRow = (cursorRow - p1(1)).coerceAtLeast(scrollTop)
                cursorCol = 0
                pendingWrap = false
            }
            'G', '`' -> {
                cursorCol = (p1(1) - 1).coerceIn(0, cols - 1)
                pendingWrap = false
            }
            'd' -> {
                cursorRow = (p1(1) - 1).coerceIn(0, rows - 1)
                pendingWrap = false
            }
            'J' -> eraseDisplay(nums.firstOrNull() ?: 0)
            'K' -> eraseLine(nums.firstOrNull() ?: 0)
            'X' -> {
                val n = p1(1)
                for (x in cursorCol until minOf(cols, cursorCol + n)) {
                    screen[cursorRow][x].reset(curFg, curBg)
                }
            }
            'P' -> deleteChars(p1(1))
            '@' -> insertChars(p1(1))
            'L' -> if (cursorRow in scrollTop..scrollBottom) scrollDown(cursorRow, scrollBottom, p1(1))
            'M' -> if (cursorRow in scrollTop..scrollBottom) scrollUp(cursorRow, scrollBottom, p1(1), saveToHistory = false)
            'S' -> scrollUp(scrollTop, scrollBottom, p1(1), saveToHistory = !inAltScreen)
            'T' -> scrollDown(scrollTop, scrollBottom, p1(1))
            'r' -> {
                val top = (p1(1) - 1).coerceIn(0, rows - 1)
                val bottom = (if (nums.size >= 2 && nums[1] > 0) nums[1] - 1 else rows - 1).coerceIn(top, rows - 1)
                scrollTop = top
                scrollBottom = bottom
                cursorRow = 0
                cursorCol = 0
                pendingWrap = false
            }
            's' -> {
                savedCursorRow = cursorRow
                savedCursorCol = cursorCol
            }
            'u' -> {
                cursorRow = savedCursorRow.coerceIn(0, rows - 1)
                cursorCol = savedCursorCol.coerceIn(0, cols - 1)
                pendingWrap = false
            }
        }
    }

    private fun setPrivateMode(mode: Int, enabled: Boolean) {
        when (mode) {
            1 -> appCursorKeys = enabled
            25 -> cursorVisible = enabled
            2004 -> bracketedPaste = enabled
            47, 1047, 1049 -> {
                if (enabled && !inAltScreen) {
                    savedMainScreen = screen
                    altSavedCursorRow = cursorRow
                    altSavedCursorCol = cursorCol
                    screen = createGrid(rows, cols)
                    inAltScreen = true
                    cursorRow = 0
                    cursorCol = 0
                    scrollTop = 0
                    scrollBottom = rows - 1
                    pendingWrap = false
                } else if (!enabled && inAltScreen) {
                    screen = savedMainScreen ?: createGrid(rows, cols)
                    savedMainScreen = null
                    inAltScreen = false
                    cursorRow = altSavedCursorRow.coerceIn(0, rows - 1)
                    cursorCol = altSavedCursorCol.coerceIn(0, cols - 1)
                    scrollTop = 0
                    scrollBottom = rows - 1
                    pendingWrap = false
                }
            }
        }
    }

    private fun putPrintable(ch: Char) {
        if (pendingWrap) {
            cursorCol = 0
            lineFeed()
            pendingWrap = false
        }
        val cell = screen[cursorRow][cursorCol]
        cell.ch = ch
        cell.fg = curFg
        cell.bg = curBg
        cell.bold = curBold
        cell.inverse = curInverse
        cell.dim = curDim
        cell.italic = curItalic
        cell.underline = curUnderline

        if (cursorCol >= cols - 1) {
            pendingWrap = true
        } else {
            cursorCol++
        }
    }

    private fun lineFeed() {
        if (cursorRow == scrollBottom) {
            val saveHistory = !inAltScreen && scrollTop == 0 && scrollBottom == rows - 1
            scrollUp(scrollTop, scrollBottom, 1, saveToHistory = saveHistory)
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
    }

    private fun scrollUp(top: Int, bottom: Int, count: Int, saveToHistory: Boolean) {
        val n = count.coerceIn(1, bottom - top + 1)
        if (saveToHistory) {
            for (i in 0 until n) {
                val archived = Array(cols) { x ->
                    val c = screen[top + i][x]
                    Cell(c.ch, c.fg, c.bg, c.bold, c.inverse, c.dim, c.italic, c.underline)
                }
                scrollback.addLast(archived)
                while (scrollback.size > maxScrollback) scrollback.removeFirst()
            }
        }
        for (y in top..bottom - n) {
            screen[y] = screen[y + n]
        }
        for (y in bottom - n + 1..bottom) {
            screen[y] = Array(cols) { Cell(fg = curFg, bg = curBg) }
        }
    }

    private fun scrollDown(top: Int, bottom: Int, count: Int) {
        val n = count.coerceIn(1, bottom - top + 1)
        for (y in bottom downTo top + n) {
            screen[y] = screen[y - n]
        }
        for (y in top until top + n) {
            screen[y] = Array(cols) { Cell(fg = curFg, bg = curBg) }
        }
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                eraseLine(0)
                for (y in cursorRow + 1 until rows) clearRow(y)
            }
            1 -> {
                for (y in 0 until cursorRow) clearRow(y)
                eraseLine(1)
            }
            2, 3 -> {
                for (y in 0 until rows) clearRow(y)
                if (mode == 3) scrollback.clear()
            }
        }
    }

    private fun eraseLine(mode: Int) {
        when (mode) {
            0 -> for (x in cursorCol until cols) screen[cursorRow][x].reset(curFg, curBg)
            1 -> for (x in 0..cursorCol) screen[cursorRow][x].reset(curFg, curBg)
            2 -> clearRow(cursorRow)
        }
    }

    private fun clearRow(y: Int) {
        for (x in 0 until cols) screen[y][x].reset(curFg, curBg)
    }

    private fun deleteChars(n: Int) {
        val row = screen[cursorRow]
        val shift = n.coerceIn(1, cols - cursorCol)
        for (x in cursorCol until cols - shift) {
            row[x].copyFrom(row[x + shift])
        }
        for (x in cols - shift until cols) {
            row[x].reset(curFg, curBg)
        }
    }

    private fun insertChars(n: Int) {
        val row = screen[cursorRow]
        val shift = n.coerceIn(1, cols - cursorCol)
        for (x in cols - 1 downTo cursorCol + shift) {
            row[x].copyFrom(row[x - shift])
        }
        for (x in cursorCol until cursorCol + shift) {
            row[x].reset(curFg, curBg)
        }
    }

    private fun resetAttrs() {
        curFg = DEFAULT_FG
        curBg = DEFAULT_BG
        curBold = false
        curInverse = false
        curDim = false
        curItalic = false
        curUnderline = false
    }

    private fun applySgr(codes: List<Int>) {
        if (codes.isEmpty()) {
            resetAttrs()
            return
        }
        var i = 0
        while (i < codes.size) {
            when (val c = codes[i]) {
                0 -> resetAttrs()
                1 -> curBold = true
                2 -> curDim = true
                3 -> curItalic = true
                4 -> curUnderline = true
                7 -> curInverse = true
                22 -> {
                    curBold = false
                    curDim = false
                }
                23 -> curItalic = false
                24 -> curUnderline = false
                27 -> curInverse = false
                39 -> curFg = DEFAULT_FG
                49 -> curBg = DEFAULT_BG
                in 30..37 -> curFg = ANSI_STANDARD[c - 30]
                in 90..97 -> curFg = ANSI_BRIGHT[c - 90]
                in 40..47 -> curBg = ANSI_STANDARD[c - 40]
                in 100..107 -> curBg = ANSI_BRIGHT[c - 100]
                38, 48 -> {
                    val isFg = (c == 38)
                    if (i + 2 < codes.size && codes[i + 1] == 5) {
                        val color = ansi256ToArgb(codes[i + 2])
                        if (isFg) curFg = color else curBg = color
                        i += 2
                    } else if (i + 4 < codes.size && codes[i + 1] == 2) {
                        val r = codes[i + 2].coerceIn(0, 255)
                        val g = codes[i + 3].coerceIn(0, 255)
                        val b = codes[i + 4].coerceIn(0, 255)
                        val color = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        if (isFg) curFg = color else curBg = color
                        i += 4
                    }
                }
            }
            i++
        }
    }

    companion object {
        const val DEFAULT_FG: Int = 0xFFE2E8F0.toInt()
        const val DEFAULT_BG: Int = 0xFF06080C.toInt()

        private val ANSI_STANDARD = intArrayOf(
            0xFF334155.toInt(), // black
            0xFFF43F5E.toInt(), // red
            0xFF34D399.toInt(), // green
            0xFFFBBF24.toInt(), // yellow
            0xFF38BDF8.toInt(), // blue
            0xFFC084FC.toInt(), // magenta
            0xFF22D3EE.toInt(), // cyan
            0xFFE2E8F0.toInt()  // white
        )

        private val ANSI_BRIGHT = intArrayOf(
            0xFF64748B.toInt(),
            0xFFFB7185.toInt(),
            0xFF6EE7B7.toInt(),
            0xFFFDE047.toInt(),
            0xFF7DD3FC.toInt(),
            0xFFD8B4FE.toInt(),
            0xFF67E8F9.toInt(),
            0xFFFFFFFF.toInt()
        )

        private fun createGrid(rows: Int, cols: Int): Array<Array<Cell>> =
            Array(rows) { Array(cols) { Cell() } }

        private fun ansi256ToArgb(code: Int): Int {
            val idx = code.coerceIn(0, 255)
            return when {
                idx < 8 -> ANSI_STANDARD[idx]
                idx < 16 -> ANSI_BRIGHT[idx - 8]
                idx < 232 -> {
                    val v = idx - 16
                    val r = (v / 36) * 51
                    val g = ((v % 36) / 6) * 51
                    val b = (v % 6) * 51
                    (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
                else -> {
                    val gray = 8 + (idx - 232) * 10
                    (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
                }
            }
        }
    }
}
