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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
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
    onExtractUrls: () -> List<String>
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

    // Termux-style Long-Press context menu (Copy • Paste • More)
    var contextMenuAnchor by remember { mutableStateOf<Offset?>(null) }
    var showMoreSheet by remember { mutableStateOf(false) }
    var showSelectTextDialog by remember { mutableStateOf(false) }
    var selectableSnapshotText by remember { mutableStateOf("") }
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

    // Auto-scroll back to bottom when new output arrives and user is already near bottom
    LaunchedEffect(snapshot.revision) {
        if (snapshot.inAltScreen) {
            scrollOffsetLines = 0f
        } else if (scrollOffsetLines < 2f) {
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

    fun openSelectText() {
        selectableSnapshotText = onCopyAll()
        showSelectTextDialog = true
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF000000))
            .imePadding()
    ) {
    val currentScrollbackSize by rememberUpdatedState(snapshot.scrollback.size)
    val currentCellHeight by rememberUpdatedState(cellHeight)

    // Slim Minimalist Session Bar (max vertical space for TUIs like agy, vim, htop)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0B0E14))
                .padding(horizontal = 10.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .background(
                            if (isRunning) LinxColors.Emerald else LinxColors.Rose,
                            shape = RoundedCornerShape(99.dp)
                        )
                )
                Spacer(modifier = Modifier.width(7.dp))
                Text(
                    text = "$shellLabel · ${snapshot.cols}×${snapshot.rows}",
                    color = LinxColors.TextSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
                if (keepScreenOn) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "WAKE",
                        color = LinxColors.Amber,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { inputViewRef?.showKeyboard() },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(Icons.Rounded.Keyboard, "Keyboard", tint = LinxColors.Cyan, modifier = Modifier.size(16.dp))
                }
                IconButton(
                    onClick = { performPaste() },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(Icons.Rounded.ContentPaste, "Paste", tint = LinxColors.TextSecondary, modifier = Modifier.size(15.dp))
                }
                IconButton(
                    onClick = { showMoreSheet = true },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(Icons.Rounded.MoreHoriz, "More", tint = LinxColors.TextSecondary, modifier = Modifier.size(16.dp))
                }
            }
        }

        // High-Speed 60fps VT100 2D Grid Canvas + Termux Zero-Drop Native IME Sink
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { sz ->
                    viewWidthPx = sz.width.toFloat()
                    viewHeightPx = sz.height.toFloat()
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            if (contextMenuAnchor != null) {
                                contextMenuAnchor = null
                            } else {
                                inputViewRef?.showKeyboard()
                            }
                        },
                        onLongPress = { pos ->
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            contextMenuAnchor = pos
                        }
                    )
                }
                .pointerInput(snapshot.inAltScreen) {
                    detectVerticalDragGestures { _, dragAmount ->
                        contextMenuAnchor = null
                        if (!snapshot.inAltScreen) {
                            val deltaLines = dragAmount / currentCellHeight
                            val maxScroll = currentScrollbackSize.toFloat()
                            scrollOffsetLines = (scrollOffsetLines + deltaLines).coerceIn(0f, maxScroll)
                        }
                    }
                }
                .pointerInput(Unit) {
                    // 2-finger pinch-to-zoom font size (exact Termux gesture!)
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        do {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } >= 2) {
                                val zoom = event.calculateZoom()
                                if (abs(zoom - 1f) > 0.015f) {
                                    fontSizeSp = (fontSizeSp * zoom).coerceIn(8f, 24f)
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        } while (event.changes.any { it.pressed })
                    }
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
                                bgPaint.color = effectiveBg
                                native.drawRect(
                                    x * cellWidth,
                                    top,
                                    (x + 1) * cellWidth,
                                    top + cellHeight,
                                    bgPaint
                                )
                            }
                        }

                        // Draw cursor block when viewing live bottom screen
                        if (scrollBack == 0 && snapshot.cursorVisible && y == snapshot.cursorRow) {
                            val cx = snapshot.cursorCol.coerceIn(0, totalCols - 1)
                            bgPaint.color = 0xAA22D3EE.toInt()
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
                            textPaint.color = if (dim) ((fg and 0x00FFFFFF) or (0x99 shl 24)) else fg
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
                    border = BorderStroke(1.dp, LinxColors.Cyan.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                        .clickable { scrollOffsetLines = 0f }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.ArrowDownward, null, tint = LinxColors.Cyan, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Bottom", color = LinxColors.Cyan, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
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

            // Termux-style Long-Press Floating Context Menu: Copy | Paste | More...
            contextMenuAnchor?.let { anchor ->
                val menuWidthPx = with(density) { 228.dp.toPx() }
                val menuHeightPx = with(density) { 46.dp.toPx() }
                val xOff = (anchor.x - menuWidthPx / 2f).coerceIn(16f, (viewWidthPx - menuWidthPx - 16f).coerceAtLeast(16f))
                val yOff = (anchor.y - menuHeightPx - 28f).coerceIn(12f, (viewHeightPx - menuHeightPx - 12f).coerceAtLeast(12f))

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF1A1F2B),
                    border = BorderStroke(1.dp, LinxColors.Cyan.copy(alpha = 0.45f)),
                    shadowElevation = 8.dp,
                    modifier = Modifier.offset { IntOffset(xOff.roundToInt(), yOff.roundToInt()) }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ContextMenuButton("Copy") {
                            contextMenuAnchor = null
                            openSelectText()
                        }
                        ContextMenuDivider()
                        ContextMenuButton("Paste") {
                            contextMenuAnchor = null
                            performPaste()
                        }
                        ContextMenuDivider()
                        ContextMenuButton("More ▾") {
                            contextMenuAnchor = null
                            showMoreSheet = true
                        }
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
                .background(Color(0xFF0A0D13))
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(36.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                TermuxExtraKey(
                    label = "ESC",
                    popupLabel = "^C",
                    modifier = Modifier.weight(1f),
                    onTap = { onSendRawBytes(byteArrayOf(0x1B)) },
                    onSwipeUp = { onSendRawBytes(byteArrayOf(0x03)) }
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
                        openSelectText()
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
                            colors = SwitchDefaults.colors(checkedTrackColor = LinxColors.Cyan)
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

    // Native Drag-Handle Text Selection Dialog (Termux Copy / Select Text)
    if (showSelectTextDialog) {
        Dialog(
            onDismissRequest = { showSelectTextDialog = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A0D13)),
                border = BorderStroke(1.dp, LinxColors.Border),
                modifier = Modifier
                    .fillMaxWidth(0.94f)
                    .fillMaxHeight(0.78f)
            ) {
                Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Select & Copy Text",
                            color = LinxColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SmallActionChip("Copy All", accent = LinxColors.Cyan) {
                                clipboard.setText(AnnotatedString(selectableSnapshotText))
                                showSelectTextDialog = false
                                toastBanner = "Copied all"
                            }
                            SmallActionChip("Close") { showSelectTextDialog = false }
                        }
                    }
                    Text(
                        text = "Tekan lama kata mana saja untuk drag & copy sebagian teks.",
                        color = LinxColors.TextSecondary,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(top = 2.dp, bottom = 10.dp)
                    )
                    val scrollState = rememberScrollState()
                    LaunchedEffect(Unit) {
                        scrollState.scrollTo(scrollState.maxValue)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .background(Color(0xFF05070B), RoundedCornerShape(10.dp))
                            .padding(10.dp)
                            .verticalScroll(scrollState)
                    ) {
                        SelectionContainer {
                            Text(
                                text = selectableSnapshotText.ifBlank { "(empty)" },
                                color = LinxColors.TextPrimary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp
                            )
                        }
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
                                        toastBanner = "URL copied"
                                    }
                            ) {
                                Text(
                                    text = url,
                                    color = LinxColors.Cyan,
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
        swipingUp -> LinxColors.Cyan.copy(alpha = 0.28f)
        modState == ModifierState.LOCKED -> LinxColors.Cyan.copy(alpha = 0.32f)
        modState == ModifierState.ARMED -> LinxColors.Cyan.copy(alpha = 0.18f)
        pressed -> Color(0xFF232938)
        else -> Color(0xFF131720)
    }
    val borderColor = when {
        modState == ModifierState.LOCKED -> LinxColors.Cyan
        modState == ModifierState.ARMED || swipingUp -> LinxColors.Cyan.copy(alpha = 0.7f)
        else -> Color(0xFF212735)
    }
    val textColor = when {
        modState != ModifierState.OFF || swipingUp -> LinxColors.Cyan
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
                    color = if (swipingUp) LinxColors.Cyan else LinxColors.TextSecondary.copy(alpha = 0.65f),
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
                        .background(LinxColors.Cyan, RoundedCornerShape(99.dp))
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
