package dev.linx.app.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Paint
import android.graphics.Typeface
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.linx.app.terminal.TerminalInputView
import dev.linx.app.terminal.Vt100GridTerminal
import dev.linx.app.ui.theme.LinxColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

private enum class ModifierState { OFF, ARMED, LOCKED }

@Composable
fun TerminalScreen(
    snapshot: Vt100GridTerminal.Snapshot,
    isRunning: Boolean,
    shellLabel: String,
    onSendInput: (String) -> Unit,
    onPasteText: (String) -> Unit,
    onSendRawBytes: (ByteArray) -> Unit,
    onResize: (rows: Int, cols: Int) -> Unit,
    onClear: () -> Unit,
    onRestart: () -> Unit,
    onCopyAll: () -> String,
    onExtractUrls: () -> List<String>,
    onOpenUrl: ((String) -> Unit)? = null,
    onOpenSidebar: (() -> Unit)? = null,
    onOpenDisplay: (() -> Unit)? = null,
    onOpenAudio: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    audioLoopbackActive: Boolean = false
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    var inputViewRef by remember { mutableStateOf<TerminalInputView?>(null) }

    var ctrlState by remember { mutableStateOf(ModifierState.OFF) }
    var altState by remember { mutableStateOf(ModifierState.OFF) }
    var shiftState by remember { mutableStateOf(ModifierState.OFF) }
    var lastCtrlTapMs by remember { mutableLongStateOf(0L) }
    var lastAltTapMs by remember { mutableLongStateOf(0L) }
    var lastShiftTapMs by remember { mutableLongStateOf(0L) }

    var fontSizeSp by remember { mutableFloatStateOf(dev.linx.app.runtime.LinxSessionManager.terminalFontSizeSp.value) }
    var scrollOffsetLines by remember { mutableFloatStateOf(0f) }
    var keepScreenOn by remember { mutableStateOf(false) }

    // Direct Termux-style on-canvas text selection (ZERO popup dialog!)
    var selActive by remember { mutableStateOf(false) }
    var selStartRow by remember { mutableIntStateOf(0) }
    var selStartCol by remember { mutableIntStateOf(0) }
    var selEndRow by remember { mutableIntStateOf(0) }
    var selEndCol by remember { mutableIntStateOf(0) }
    var showMoreSheet by remember { mutableStateOf(false) }
    var showUrlsDialog by remember { mutableStateOf(false) }
    var detectedUrls by remember { mutableStateOf<List<String>>(emptyList()) }
    var toastBanner by remember { mutableStateOf<String?>(null) }

    // Start at 0f (unmeasured) so leaving/re-entering Terminal NEVER sends fake 1080x1200 SIGWINCH to TUIs like agy!
    var viewWidthPx by remember { mutableFloatStateOf(0f) }
    var viewHeightPx by remember { mutableFloatStateOf(0f) }
    var lastRows by remember { mutableIntStateOf(snapshot.rows) }
    var lastCols by remember { mutableIntStateOf(snapshot.cols) }

    LaunchedEffect(fontSizeSp) {
        dev.linx.app.runtime.LinxSessionManager.setTerminalFontSizeSp(fontSizeSp)
    }

    val textSizePx = with(density) { fontSizeSp.sp.toPx() }
    val textPaint = remember(textSizePx) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            textSize = textSizePx
        }
    }
    val bgPaint = remember { Paint() }
    val cellWidth = remember(textPaint) { textPaint.measureText("M").coerceAtLeast(7f) }
    val fontMetrics = remember(textPaint) { textPaint.fontMetrics }
    val cellHeight = remember(fontMetrics) {
        (fontMetrics.descent - fontMetrics.ascent + fontMetrics.leading + 2f).coerceAtLeast(14f)
    }

    // Keep screen on flag synced to Activity window
    DisposableEffect(keepScreenOn) {
        val window = (context as? Activity)?.window
        if (keepScreenOn) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Debounced resize: ignores unmeasured 0px frames and transient rotation/tab-switch states so agy TUI stays clean!
    LaunchedEffect(viewWidthPx, viewHeightPx, cellWidth, cellHeight) {
        if (viewWidthPx <= 32f || viewHeightPx <= 32f) return@LaunchedEffect
        delay(140L)
        val padPx = with(density) { 8.dp.toPx() }
        val newCols = floor((viewWidthPx - padPx * 2) / cellWidth).toInt().coerceIn(24, 240)
        val newRows = floor((viewHeightPx - padPx * 2) / cellHeight).toInt().coerceIn(8, 120)
        if (newRows != lastRows || newCols != lastCols) {
            lastRows = newRows
            lastCols = newCols
            onResize(newRows, newCols)
        }
    }

    // Auto-clear brief toast banner
    LaunchedEffect(toastBanner) {
        if (toastBanner != null) {
            delay(1600L)
            toastBanner = null
        }
    }

    // Auto-scroll back to bottom when new output arrives and user is already near bottom (paused during copy selection)
    LaunchedEffect(snapshot.revision) {
        if (snapshot.inAltScreen) {
            scrollOffsetLines = 0f
        } else if (!selActive && scrollOffsetLines < 2f) {
            scrollOffsetLines = 0f
        }
    }

    fun consumeOneShotModifiers() {
        if (ctrlState == ModifierState.ARMED) ctrlState = ModifierState.OFF
        if (altState == ModifierState.ARMED) altState = ModifierState.OFF
        if (shiftState == ModifierState.ARMED) shiftState = ModifierState.OFF
    }

    fun toggleModifier(
        current: ModifierState,
        lastTap: Long,
        setLastTap: (Long) -> Unit,
        setState: (ModifierState) -> Unit
    ) {
        val now = System.currentTimeMillis()
        val next = when (current) {
            ModifierState.OFF -> ModifierState.ARMED
            ModifierState.ARMED -> if (now - lastTap < 420L) ModifierState.LOCKED else ModifierState.OFF
            ModifierState.LOCKED -> ModifierState.OFF
        }
        setLastTap(now)
        setState(next)
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    fun sendArrow(dir: Char) {
        val shift = shiftState != ModifierState.OFF
        val alt = altState != ModifierState.OFF
        val ctrl = ctrlState != ModifierState.OFF
        val mod = 1 + (if (shift) 1 else 0) + (if (alt) 2 else 0) + (if (ctrl) 4 else 0)
        val seq = when {
            mod > 1 -> "\u001B[1;${mod}$dir"
            snapshot.appCursorKeys -> "\u001BO$dir"
            else -> "\u001B[$dir"
        }
        onSendInput(seq)
        consumeOneShotModifiers()
    }

    fun sendTab(forceShiftTab: Boolean = false) {
        val isShift = forceShiftTab || shiftState != ModifierState.OFF
        if (isShift) {
            onSendInput("\u001B[Z")
        } else {
            onSendRawBytes(byteArrayOf(0x09))
        }
        consumeOneShotModifiers()
    }

    fun performPaste() {
        val clip = clipboard.getText()?.text
        if (!clip.isNullOrEmpty()) {
            onPasteText(clip)
            scrollOffsetLines = 0f
            toastBanner = "Pasted (${clip.length} chars)"
        } else {
            toastBanner = "Clipboard kosong"
        }
    }

    fun scrollbackSize(): Int = if (snapshot.inAltScreen) 0 else snapshot.scrollback.size

    fun totalVirtualRows(): Int = scrollbackSize() + snapshot.rows

    fun currentTopVirtualRow(): Int {
        val sbSize = scrollbackSize()
        val scrollBack = scrollOffsetLines.toInt().coerceIn(0, sbSize)
        return sbSize - scrollBack
    }

    fun getVirtualRowCells(virtualRow: Int): Array<Vt100GridTerminal.Cell>? {
        val sbSize = scrollbackSize()
        return if (virtualRow < sbSize) {
            snapshot.scrollback.getOrNull(virtualRow)
        } else {
            snapshot.grid.getOrNull(virtualRow - sbSize)
        }
    }

    fun normalizedSelection(): Pair<Pair<Int, Int>, Pair<Int, Int>> {
        val a = selStartRow to selStartCol
        val b = selEndRow to selEndCol
        return if (a.first < b.first || (a.first == b.first && a.second <= b.second)) a to b else b to a
    }

    fun extractSelectedText(): String {
        val (start, end) = normalizedSelection()
        val maxVirtual = (totalVirtualRows() - 1).coerceAtLeast(0)
        val r0 = start.first.coerceIn(0, maxVirtual)
        val r1 = end.first.coerceIn(0, maxVirtual)
        val sb = StringBuilder()
        for (r in r0..r1) {
            val row = getVirtualRowCells(r) ?: continue
            val c0 = if (r == r0) start.second.coerceIn(0, row.size - 1) else 0
            val c1 = if (r == r1) end.second.coerceIn(0, row.size - 1) else (row.size - 1)
            if (c0 <= c1) {
                val line = StringBuilder()
                for (c in c0..c1) line.append(row[c].ch)
                sb.append(line.toString().trimEnd())
            }
            if (r < r1) sb.append('\n')
        }
        return sb.toString()
    }

    fun startOrExtendSelectionAt(pos: Offset) {
        val padPx = with(density) { 4.dp.toPx() }
        val viewportR = floor((pos.y - padPx) / cellHeight).toInt().coerceIn(0, (snapshot.rows - 1).coerceAtLeast(0))
        val c = floor((pos.x - padPx) / cellWidth).toInt().coerceIn(0, (snapshot.cols - 1).coerceAtLeast(0))
        val virtualR = (currentTopVirtualRow() + viewportR).coerceIn(0, (totalVirtualRows() - 1).coerceAtLeast(0))
        val row = getVirtualRowCells(virtualR)
        var c0 = c
        var c1 = c
        if (row != null && c < row.size && !row[c].ch.isWhitespace()) {
            while (c0 > 0 && !row[c0 - 1].ch.isWhitespace()) c0--
            while (c1 < row.size - 1 && !row[c1 + 1].ch.isWhitespace()) c1++
        }
        if (selActive) {
            // Long-press again after scrolling extends selection cleanly to this word!
            selEndRow = virtualR
            selEndCol = c1
        } else {
            selStartRow = virtualR
            selStartCol = c0
            selEndRow = virtualR
            selEndCol = c1
            selActive = true
        }
    }

    fun copySelectedText() {
        val text = extractSelectedText()
        if (text.isNotEmpty()) {
            clipboard.setText(AnnotatedString(text))
            toastBanner = "Copied (${text.length} chars)"
        }
        selActive = false
    }

    fun selectAllVisible() {
        val topV = currentTopVirtualRow()
        selStartRow = topV
        selStartCol = 0
        selEndRow = (topV + snapshot.rows - 1).coerceIn(0, (totalVirtualRows() - 1).coerceAtLeast(0))
        selEndCol = (snapshot.cols - 1).coerceAtLeast(0)
        selActive = true
    }

    // Keep native TerminalInputView callbacks bound to latest state
    LaunchedEffect(inputViewRef, snapshot.appCursorKeys, ctrlState, altState, shiftState) {
        inputViewRef?.let { view ->
            view.onTextInput = { text ->
                scrollOffsetLines = 0f
                onSendInput(text)
            }
            view.onRawBytes = { bytes ->
                scrollOffsetLines = 0f
                onSendRawBytes(bytes)
            }
            view.isAppCursorKeys = { snapshot.appCursorKeys }
            view.isCtrlActive = { ctrlState != ModifierState.OFF }
            view.isAltActive = { altState != ModifierState.OFF }
            view.isShiftActive = { shiftState != ModifierState.OFF }
            view.onConsumeOneShotModifiers = { consumeOneShotModifiers() }
        }
    }

    val terminalBackground = LinxColors.Bg
    val terminalFg = LinxColors.TextPrimary.toArgb()
    val terminalBg = terminalBackground.toArgb()
    val cursorColor = LinxColors.Accent.copy(alpha = 0.53f).toArgb()
    val selectionColor = LinxColors.Accent.copy(alpha = 0.25f).toArgb()

    fun themedTerminalColor(color: Int): Int = when (color) {
        Vt100GridTerminal.DEFAULT_FG -> terminalFg
        Vt100GridTerminal.DEFAULT_BG -> terminalBg
        else -> color
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(terminalBackground)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        val currentScrollbackSize by rememberUpdatedState(snapshot.scrollback.size)
        val currentCellHeight by rememberUpdatedState(cellHeight)
        val currentInAltScreen by rememberUpdatedState(snapshot.inAltScreen)
        val currentFontSizeSp by rememberUpdatedState(fontSizeSp)

        // Pure Termux-style full-screen VT100 2D Grid Canvas (zero header bar!)
        // Supports: 2-finger pinch-to-zoom, 1-finger vertical scroll (including during copy mode!),
        // long-press word select + scroll + long-press extend, and left-edge swipe pass-through to drawer.
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { sz ->
                    viewWidthPx = sz.width.toFloat()
                    viewHeightPx = sz.height.toFloat()
                }
                .pointerInput(Unit) {
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var wasMultiTouch = false
                        var isVerticalScroll = false
                        var totalDx = 0f
                        var totalDy = 0f
                        var activeFont = currentFontSizeSp
                        do {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.size >= 2) {
                                wasMultiTouch = true
                                val zoom = event.calculateZoom()
                                if (abs(zoom - 1f) > 0.004f) {
                                    activeFont = (activeFont * zoom).coerceIn(8f, 24f)
                                    fontSizeSp = activeFont
                                    toastBanner = "Font ${activeFont.roundToInt()}sp"
                                }
                                event.changes.forEach { it.consume() }
                            } else if (!wasMultiTouch && pressed.size == 1) {
                                val change = pressed[0]
                                val dx = change.position.x - change.previousPosition.x
                                val dy = change.position.y - change.previousPosition.y
                                totalDx += dx
                                totalDy += dy
                                if (!isVerticalScroll && abs(totalDy) > touchSlop && abs(totalDy) >= abs(totalDx)) {
                                    isVerticalScroll = true
                                }
                                // Leave horizontal left-edge swipes unconsumed so the Termux sidebar drawer opens!
                                if (isVerticalScroll && !currentInAltScreen) {
                                    val deltaLines = dy / currentCellHeight
                                    val maxScroll = currentScrollbackSize.toFloat()
                                    scrollOffsetLines = (scrollOffsetLines + deltaLines).coerceIn(0f, maxScroll)
                                    change.consume()
                                }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            if (selActive) {
                                selActive = false
                            } else {
                                inputViewRef?.showKeyboard()
                            }
                        },
                        onLongPress = { pos ->
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            startOrExtendSelectionAt(pos)
                        }
                    )
                }
        ) {
            // Native 1dp Zero-Drop Android IME View (InputType.TYPE_NULL -> zero dropped keystrokes!)
            AndroidView(
                factory = { ctx ->
                    TerminalInputView(ctx).also { view ->
                        inputViewRef = view
                    }
                },
                modifier = Modifier.size(1.dp)
            )

            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(4.dp)
            ) {
                val sbSize = if (snapshot.inAltScreen) 0 else snapshot.scrollback.size
                val scrollBack = scrollOffsetLines.toInt().coerceIn(0, sbSize)
                val totalRows = snapshot.rows
                val totalCols = snapshot.cols
                val baselineOffset = -fontMetrics.ascent

                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    for (y in 0 until totalRows) {
                        val rowCells = if (scrollBack > 0) {
                            val virtualIdx = sbSize - scrollBack + y
                            if (virtualIdx < sbSize) {
                                snapshot.scrollback[virtualIdx]
                            } else {
                                val screenIdx = virtualIdx - sbSize
                                if (screenIdx in 0 until totalRows) snapshot.grid[screenIdx] else null
                            }
                        } else {
                            snapshot.grid[y]
                        } ?: continue

                        val top = y * cellHeight
                        val baseline = top + baselineOffset
                        val colsToDraw = minOf(totalCols, rowCells.size)

                        // Draw non-default cell backgrounds
                        for (x in 0 until colsToDraw) {
                            val cell = rowCells[x]
                            val effectiveBg = if (cell.inverse) cell.fg else cell.bg
                            if (effectiveBg != Vt100GridTerminal.DEFAULT_BG) {
                                bgPaint.color = themedTerminalColor(effectiveBg)
                                native.drawRect(
                                    x * cellWidth,
                                    top,
                                    (x + 1) * cellWidth,
                                    top + cellHeight,
                                    bgPaint
                                )
                            }
                        }

                        // Draw direct on-canvas text selection highlight (using absolute virtual line index!)
                        if (selActive) {
                            val virtualY = (sbSize - scrollBack) + y
                            val (s0, s1) = normalizedSelection()
                            if (virtualY in s0.first..s1.first) {
                                val hc0 = if (virtualY == s0.first) s0.second.coerceIn(0, colsToDraw - 1) else 0
                                val hc1 = if (virtualY == s1.first) s1.second.coerceIn(0, colsToDraw - 1) else (colsToDraw - 1)
                                if (hc0 <= hc1) {
                                    bgPaint.color = selectionColor
                                    native.drawRect(
                                        hc0 * cellWidth,
                                        top,
                                        (hc1 + 1) * cellWidth,
                                        top + cellHeight,
                                        bgPaint
                                    )
                                }
                            }
                        }

                        // Draw cursor block when viewing live bottom screen
                        if (scrollBack == 0 && snapshot.cursorVisible && y == snapshot.cursorRow) {
                            val cx = snapshot.cursorCol.coerceIn(0, totalCols - 1)
                            bgPaint.color = cursorColor
                            native.drawRect(
                                cx * cellWidth,
                                top,
                                (cx + 1) * cellWidth,
                                top + cellHeight,
                                bgPaint
                            )
                        }

                        // Batch contiguous runs with identical text styling for 60fps performance
                        var x = 0
                        while (x < colsToDraw) {
                            val startCell = rowCells[x]
                            if (startCell.ch == ' ' && !startCell.underline) {
                                x++
                                continue
                            }
                            val fg = if (startCell.inverse) startCell.bg else startCell.fg
                            val bold = startCell.bold
                            val dim = startCell.dim
                            val italic = startCell.italic
                            val underline = startCell.underline
                            val runStart = x
                            val runBuf = StringBuilder()
                            while (x < colsToDraw) {
                                val c = rowCells[x]
                                val cFg = if (c.inverse) c.bg else c.fg
                                if (cFg != fg || c.bold != bold || c.dim != dim || c.italic != italic || c.underline != underline) {
                                    break
                                }
                                runBuf.append(c.ch)
                                x++
                            }
                            val mappedFg = themedTerminalColor(fg)
                            textPaint.color = if (dim) ((mappedFg and 0x00FFFFFF) or (0x99 shl 24)) else mappedFg
                            textPaint.isFakeBoldText = bold
                            textPaint.textSkewX = if (italic) -0.22f else 0f
                            textPaint.isUnderlineText = underline
                            native.drawText(runBuf.toString(), runStart * cellWidth, baseline, textPaint)
                        }
                    }
                }
            }

            // Jump-to-bottom pill when user scrolled up in scrollback history
            if (!snapshot.inAltScreen && scrollOffsetLines >= 2f) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = LinxColors.SurfaceElevated.copy(alpha = 0.92f),
                    border = BorderStroke(1.dp, LinxColors.Accent.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                        .clickable { scrollOffsetLines = 0f }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.ArrowDownward, null, tint = LinxColors.Accent, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Bottom", color = LinxColors.Accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            // Brief confirmation toast pill (Paste / Copy)
            toastBanner?.let { msg ->
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = LinxColors.SurfaceElevated.copy(alpha = 0.95f),
                    border = BorderStroke(1.dp, LinxColors.Border),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 10.dp)
                ) {
                    Text(
                        text = msg,
                        color = LinxColors.TextPrimary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
            }

            // Termux-style Draggable Start/End Teardrop Selection Handles + Inline Copy/Paste Bar
            // Anchored to absolute virtual line indices so scrolling in copy mode works seamlessly!
            if (selActive) {
                val padPx = with(density) { 4.dp.toPx() }
                val handleSizePx = with(density) { 28.dp.toPx() }
                val edgeZonePx = with(density) { 42.dp.toPx() }
                val topVirtual = currentTopVirtualRow()
                val maxVirtual = (totalVirtualRows() - 1).coerceAtLeast(0)
                val (normStart, normEnd) = normalizedSelection()

                val startViewportRow = selStartRow - topVirtual
                val endViewportRow = selEndRow - topVirtual

                // Start handle (visible when within viewport; auto-scrolls when dragged near top/bottom edge!)
                if (startViewportRow in -1..snapshot.rows) {
                    val startX = (padPx + selStartCol * cellWidth - handleSizePx * 0.5f)
                        .coerceIn(0f, (viewWidthPx - handleSizePx).coerceAtLeast(0f))
                    val startY = (padPx + (startViewportRow + 1) * cellHeight)
                        .coerceIn(0f, (viewHeightPx - handleSizePx).coerceAtLeast(0f))
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(startX.roundToInt(), startY.roundToInt()) }
                            .size(28.dp)
                            .pointerInput(snapshot.rows, snapshot.cols, cellWidth, cellHeight) {
                                var dragX = padPx + selStartCol * cellWidth
                                var dragY = padPx + (selStartRow - currentTopVirtualRow()) * cellHeight
                                detectDragGestures(
                                    onDragStart = {
                                        dragX = padPx + selStartCol * cellWidth
                                        dragY = padPx + (selStartRow - currentTopVirtualRow()) * cellHeight
                                    }
                                ) { change, dragAmount ->
                                    change.consume()
                                    dragX = (dragX + dragAmount.x).coerceIn(padPx, (viewWidthPx - padPx).coerceAtLeast(padPx))
                                    dragY = (dragY + dragAmount.y).coerceIn(0f, viewHeightPx.coerceAtLeast(1f))
                                    if (!currentInAltScreen) {
                                        val maxSb = currentScrollbackSize.toFloat()
                                        if (dragY < edgeZonePx && dragAmount.y < 0f) {
                                            scrollOffsetLines = (scrollOffsetLines + 0.65f).coerceIn(0f, maxSb)
                                        } else if (dragY > viewHeightPx - edgeZonePx && dragAmount.y > 0f) {
                                            scrollOffsetLines = (scrollOffsetLines - 0.65f).coerceIn(0f, maxSb)
                                        }
                                    }
                                    selStartCol = floor((dragX - padPx) / cellWidth).toInt().coerceIn(0, (snapshot.cols - 1).coerceAtLeast(0))
                                    val vpRow = floor((dragY - padPx) / cellHeight).toInt().coerceIn(0, (snapshot.rows - 1).coerceAtLeast(0))
                                    selStartRow = (currentTopVirtualRow() + vpRow).coerceIn(0, maxVirtual)
                                }
                            },
                        contentAlignment = Alignment.TopCenter
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .background(
                                    LinxColors.Accent,
                                    RoundedCornerShape(topStart = 2.dp, topEnd = 10.dp, bottomStart = 10.dp, bottomEnd = 10.dp)
                                )
                        )
                    }
                }

                // End handle (visible when within viewport; auto-scrolls when dragged near top/bottom edge!)
                if (endViewportRow in -1..snapshot.rows) {
                    val endX = (padPx + (selEndCol + 1) * cellWidth - handleSizePx * 0.5f)
                        .coerceIn(0f, (viewWidthPx - handleSizePx).coerceAtLeast(0f))
                    val endY = (padPx + (endViewportRow + 1) * cellHeight)
                        .coerceIn(0f, (viewHeightPx - handleSizePx).coerceAtLeast(0f))
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(endX.roundToInt(), endY.roundToInt()) }
                            .size(28.dp)
                            .pointerInput(snapshot.rows, snapshot.cols, cellWidth, cellHeight) {
                                var dragX = padPx + selEndCol * cellWidth
                                var dragY = padPx + (selEndRow - currentTopVirtualRow()) * cellHeight
                                detectDragGestures(
                                    onDragStart = {
                                        dragX = padPx + selEndCol * cellWidth
                                        dragY = padPx + (selEndRow - currentTopVirtualRow()) * cellHeight
                                    }
                                ) { change, dragAmount ->
                                    change.consume()
                                    dragX = (dragX + dragAmount.x).coerceIn(padPx, (viewWidthPx - padPx).coerceAtLeast(padPx))
                                    dragY = (dragY + dragAmount.y).coerceIn(0f, viewHeightPx.coerceAtLeast(1f))
                                    if (!currentInAltScreen) {
                                        val maxSb = currentScrollbackSize.toFloat()
                                        if (dragY < edgeZonePx && dragAmount.y < 0f) {
                                            scrollOffsetLines = (scrollOffsetLines + 0.65f).coerceIn(0f, maxSb)
                                        } else if (dragY > viewHeightPx - edgeZonePx && dragAmount.y > 0f) {
                                            scrollOffsetLines = (scrollOffsetLines - 0.65f).coerceIn(0f, maxSb)
                                        }
                                    }
                                    selEndCol = floor((dragX - padPx) / cellWidth).toInt().coerceIn(0, (snapshot.cols - 1).coerceAtLeast(0))
                                    val vpRow = floor((dragY - padPx) / cellHeight).toInt().coerceIn(0, (snapshot.rows - 1).coerceAtLeast(0))
                                    selEndRow = (currentTopVirtualRow() + vpRow).coerceIn(0, maxVirtual)
                                }
                            },
                        contentAlignment = Alignment.TopCenter
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .background(
                                    LinxColors.Accent,
                                    RoundedCornerShape(topStart = 10.dp, topEnd = 2.dp, bottomStart = 10.dp, bottomEnd = 10.dp)
                                )
                        )
                    }
                }

                // Floating Inline Action Bar: Copy | Paste | All | More | Close
                // Stays visible at top when user scrolls selection partially off-screen!
                val normStartVp = normStart.first - topVirtual
                val normEndVp = normEnd.first - topVirtual
                val barY = when {
                    normStartVp !in 0 until snapshot.rows -> with(density) { 8.dp.toPx() }
                    normStartVp >= 2 -> (padPx + normStartVp * cellHeight - with(density) { 46.dp.toPx() }).coerceAtLeast(8f)
                    else -> (padPx + (normEndVp.coerceIn(0, snapshot.rows - 1) + 2) * cellHeight + with(density) { 8.dp.toPx() })
                        .coerceAtMost((viewHeightPx - with(density) { 48.dp.toPx() }).coerceAtLeast(8f))
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = LinxColors.SurfaceElevated,
                    border = BorderStroke(1.dp, LinxColors.Accent.copy(alpha = 0.55f)),
                    shadowElevation = 8.dp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .offset { IntOffset(0, barY.roundToInt()) }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ContextMenuButton("Copy") { copySelectedText() }
                        ContextMenuDivider()
                        ContextMenuButton("Paste") {
                            selActive = false
                            performPaste()
                        }
                        ContextMenuDivider()
                        ContextMenuButton("All") { selectAllVisible() }
                        ContextMenuDivider()
                        ContextMenuButton("More") {
                            selActive = false
                            showMoreSheet = true
                        }
                        ContextMenuDivider()
                        ContextMenuButton("✕") { selActive = false }
                    }
                }
            }
        }

        // Exact User Termux 2x6 Extra Keys Layout (matching ~/.termux/termux.properties!)
        // Row 1: ESC (popup ^C/Menu) | SHIFT | PGUP (popup PGDN) | HOME | UP   | END
        // Row 2: TAB (popup S-TAB)   | CTRL  | ALT               | LEFT | DOWN | RIGHT
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(LinxColors.Surface)
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(36.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                TermuxExtraKey(
                    label = "ESC",
                    popupLabel = if (onOpenSidebar != null) "MENU" else "^C",
                    modifier = Modifier.weight(1f),
                    onTap = { onSendRawBytes(byteArrayOf(0x1B)) },
                    onSwipeUp = {
                        if (onOpenSidebar != null) onOpenSidebar()
                        else onSendRawBytes(byteArrayOf(0x03))
                    }
                )
                TermuxExtraKey(
                    label = "SHIFT",
                    modState = shiftState,
                    modifier = Modifier.weight(1f),
                    onTap = { toggleModifier(shiftState, lastShiftTapMs, { lastShiftTapMs = it }) { shiftState = it } }
                )
                TermuxExtraKey(
                    label = "PGUP",
                    popupLabel = "PGDN",
                    modifier = Modifier.weight(1f),
                    onTap = { onSendInput("\u001B[5~") },
                    onSwipeUp = { onSendInput("\u001B[6~") }
                )
                TermuxExtraKey(
                    label = "HOME",
                    modifier = Modifier.weight(1f),
                    onTap = { onSendInput(if (snapshot.appCursorKeys) "\u001BOH" else "\u001B[H") }
                )
                TermuxExtraKey(
                    label = "▲",
                    repeatable = true,
                    modifier = Modifier.weight(1f),
                    onTap = { sendArrow('A') }
                )
                TermuxExtraKey(
                    label = "END",
                    modifier = Modifier.weight(1f),
                    onTap = { onSendInput(if (snapshot.appCursorKeys) "\u001BOF" else "\u001B[F") }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().height(36.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                TermuxExtraKey(
                    label = "TAB",
                    popupLabel = "S-TAB",
                    modifier = Modifier.weight(1f),
                    onTap = { sendTab(forceShiftTab = false) },
                    onSwipeUp = { sendTab(forceShiftTab = true) }
                )
                TermuxExtraKey(
                    label = "CTRL",
                    modState = ctrlState,
                    modifier = Modifier.weight(1f),
                    onTap = { toggleModifier(ctrlState, lastCtrlTapMs, { lastCtrlTapMs = it }) { ctrlState = it } }
                )
                TermuxExtraKey(
                    label = "ALT",
                    modState = altState,
                    modifier = Modifier.weight(1f),
                    onTap = { toggleModifier(altState, lastAltTapMs, { lastAltTapMs = it }) { altState = it } }
                )
                TermuxExtraKey(
                    label = "◀",
                    repeatable = true,
                    modifier = Modifier.weight(1f),
                    onTap = { sendArrow('D') }
                )
                TermuxExtraKey(
                    label = "▼",
                    repeatable = true,
                    modifier = Modifier.weight(1f),
                    onTap = { sendArrow('B') }
                )
                TermuxExtraKey(
                    label = "▶",
                    repeatable = true,
                    modifier = Modifier.weight(1f),
                    onTap = { sendArrow('C') }
                )
            }
        }
    }

    // Termux "More..." Action Sheet Dialog
    if (showMoreSheet) {
        Dialog(onDismissRequest = { showMoreSheet = false }) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = LinxColors.Surface),
                border = BorderStroke(1.dp, LinxColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "Terminal Actions",
                        color = LinxColors.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 10.dp)
                    )
                    MoreActionRow(Icons.Rounded.TextFields, "Select text") {
                        showMoreSheet = false
                        selectAllVisible()
                    }
                    MoreActionRow(Icons.Rounded.ContentCopy, "Copy all output") {
                        showMoreSheet = false
                        clipboard.setText(AnnotatedString(onCopyAll()))
                        toastBanner = "Copied all output"
                    }
                    MoreActionRow(Icons.Rounded.Link, "Select URL") {
                        showMoreSheet = false
                        detectedUrls = onExtractUrls()
                        showUrlsDialog = true
                    }
                    MoreActionRow(Icons.Rounded.Share, "Share transcript") {
                        showMoreSheet = false
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, onCopyAll())
                        }
                        runCatching { context.startActivity(Intent.createChooser(shareIntent, "Share terminal output")) }
                    }

                    HorizontalDivider(color = LinxColors.Border, modifier = Modifier.padding(vertical = 8.dp))

                    // Font Size Control
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Font size (${fontSizeSp.roundToInt()}sp)",
                            color = LinxColors.TextPrimary,
                            fontSize = 13.sp
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SmallActionChip("−") { fontSizeSp = (fontSizeSp - 1f).coerceAtLeast(8f) }
                            SmallActionChip("12") { fontSizeSp = 12f }
                            SmallActionChip("+") { fontSizeSp = (fontSizeSp + 1f).coerceAtMost(24f) }
                        }
                    }

                    // Keep Screen On Toggle
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Keep screen on", color = LinxColors.TextPrimary, fontSize = 13.sp)
                        Switch(
                            checked = keepScreenOn,
                            onCheckedChange = { keepScreenOn = it },
                            colors = SwitchDefaults.colors(checkedTrackColor = LinxColors.Accent)
                        )
                    }

                    HorizontalDivider(color = LinxColors.Border, modifier = Modifier.padding(vertical = 8.dp))

                    MoreActionRow(Icons.Rounded.DeleteSweep, "Reset / Clear terminal") {
                        showMoreSheet = false
                        onClear()
                        scrollOffsetLines = 0f
                    }
                    MoreActionRow(Icons.Rounded.Refresh, "Restart shell", tint = LinxColors.Rose) {
                        showMoreSheet = false
                        onRestart()
                        scrollOffsetLines = 0f
                    }
                }
            }
        }
    }

    // Select URL Dialog
    if (showUrlsDialog) {
        Dialog(onDismissRequest = { showUrlsDialog = false }) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = LinxColors.Surface),
                border = BorderStroke(1.dp, LinxColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "Detected URLs",
                        color = LinxColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    if (detectedUrls.isEmpty()) {
                        Text("Tidak ada URL di layar terminal.", color = LinxColors.TextSecondary, fontSize = 12.sp)
                    } else {
                        detectedUrls.takeLast(12).reversed().forEach { url ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = LinxColors.SurfaceElevated,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 3.dp)
                                    .clickable {
                                        clipboard.setText(AnnotatedString(url))
                                        showUrlsDialog = false
                                        if (onOpenUrl != null) {
                                            toastBanner = "Opening in Linx Firefox..."
                                            onOpenUrl(url)
                                        } else {
                                            toastBanner = "URL copied"
                                        }
                                    }
                            ) {
                                Text(
                                    text = url,
                                    color = LinxColors.Accent,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.5.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TermuxExtraKey(
    label: String,
    popupLabel: String? = null,
    modState: ModifierState = ModifierState.OFF,
    repeatable: Boolean = false,
    modifier: Modifier = Modifier,
    onTap: () -> Unit,
    onSwipeUp: (() -> Unit)? = null
) {
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnSwipeUp by rememberUpdatedState(onSwipeUp)
    var pressed by remember { mutableStateOf(false) }
    var swipingUp by remember { mutableStateOf(false) }

    val bgColor = when {
        swipingUp -> LinxColors.Accent.copy(alpha = 0.28f)
        modState == ModifierState.LOCKED -> LinxColors.Accent.copy(alpha = 0.32f)
        modState == ModifierState.ARMED -> LinxColors.Accent.copy(alpha = 0.18f)
        pressed -> LinxColors.SurfaceElevated
        else -> LinxColors.Bg
    }
    val borderColor = when {
        modState == ModifierState.LOCKED -> LinxColors.Accent
        modState == ModifierState.ARMED || swipingUp -> LinxColors.Accent.copy(alpha = 0.7f)
        else -> LinxColors.Border
    }
    val textColor = when {
        modState != ModifierState.OFF || swipingUp -> LinxColors.Accent
        else -> LinxColors.TextPrimary
    }

    Surface(
        shape = RoundedCornerShape(7.dp),
        color = bgColor,
        border = BorderStroke(if (modState == ModifierState.LOCKED) 1.2.dp else 0.8.dp, borderColor),
        modifier = modifier
            .fillMaxHeight()
            .pointerInput(repeatable) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    swipingUp = false
                    var repeatJob: Job? = null
                    var didRepeat = false

                    if (repeatable) {
                        repeatJob = scope.launch {
                            delay(340L)
                            didRepeat = true
                            while (true) {
                                currentOnTap()
                                delay(55L)
                            }
                        }
                    }

                    val startY = down.position.y
                    var released = false
                    while (!released) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null || !change.pressed) {
                            released = true
                        } else if (currentOnSwipeUp != null) {
                            swipingUp = (startY - change.position.y) > 26f
                        }
                    }

                    repeatJob?.cancel()
                    val triggeredPopup = swipingUp && currentOnSwipeUp != null
                    pressed = false
                    swipingUp = false

                    if (!didRepeat) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (triggeredPopup) {
                            currentOnSwipeUp?.invoke()
                        } else {
                            currentOnTap()
                        }
                    }
                }
            }
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // Subtle Termux-style top-right popup hint (e.g. PGDN on PGUP, S-TAB on TAB, ^C on ESC)
            if (popupLabel != null) {
                Text(
                    text = popupLabel,
                    color = if (swipingUp) LinxColors.Accent else LinxColors.TextSecondary.copy(alpha = 0.65f),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 7.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 1.dp, end = 3.dp)
                )
            }
            Text(
                text = if (swipingUp && popupLabel != null) popupLabel else label,
                color = textColor,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = if (modState == ModifierState.LOCKED) FontWeight.ExtraBold else FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.Center)
            )
            // Bottom lock bar indicator when CTRL/ALT/SHIFT is double-tap LOCKED
            if (modState == ModifierState.LOCKED) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 2.dp)
                        .width(16.dp)
                        .height(2.dp)
                        .background(LinxColors.Accent, RoundedCornerShape(99.dp))
                )
            }
        }
    }
}

@Composable
private fun ContextMenuButton(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        color = LinxColors.TextPrimary,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp)
    )
}

@Composable
private fun ContextMenuDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(18.dp)
            .background(LinxColors.Border)
    )
}

@Composable
private fun MoreActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color = LinxColors.TextPrimary,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 9.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(12.dp))
        Text(label, color = tint, fontSize = 13.5.sp)
    }
}

@Composable
private fun SmallActionChip(
    label: String,
    accent: Color = LinxColors.TextPrimary,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = LinxColors.SurfaceElevated,
        border = BorderStroke(1.dp, LinxColors.Border),
        modifier = Modifier.clickable { onClick() }
    ) {
        Text(
            text = label,
            color = accent,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}
