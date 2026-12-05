package dev.linx.app.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.linx.app.terminal.Vt100GridTerminal
import dev.linx.app.ui.theme.LinxColors
import kotlin.math.floor

@Composable
fun TerminalScreen(
    snapshot: Vt100GridTerminal.Snapshot,
    isRunning: Boolean,
    shellLabel: String,
    onSendInput: (String) -> Unit,
    onSendRawBytes: (ByteArray) -> Unit,
    onResize: (rows: Int, cols: Int) -> Unit,
    onClear: () -> Unit,
    onRestart: () -> Unit,
    onCopyAll: () -> String
) {
    val clipboard = LocalClipboardManager.current
    val density = LocalDensity.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val rawFocusRequester = remember { FocusRequester() }

    // RAW mode streams every keystroke live (ready for agy, nano, htop, vim!)
    var rawMode by remember { mutableStateOf(true) }
    var ctrlSticky by remember { mutableStateOf(false) }
    var altSticky by remember { mutableStateOf(false) }
    var scrollOffsetLines by remember { mutableFloatStateOf(0f) }
    var lineCommandText by remember { mutableStateOf("") }

    // Sentinel-based TextFieldValue so pressing Backspace on empty always delivers 0x7F across all IMEs
    val sentinel = " "
    var rawField by remember { mutableStateOf(TextFieldValue(sentinel, TextRange(1))) }

    var lastRows by remember { mutableIntStateOf(snapshot.rows) }
    var lastCols by remember { mutableIntStateOf(snapshot.cols) }

    val textSizePx = with(density) { 12.sp.toPx() }
    val textPaint = remember(textSizePx) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            textSize = textSizePx
        }
    }
    val bgPaint = remember { Paint() }
    val cellWidth = remember(textPaint) { textPaint.measureText("M").coerceAtLeast(8f) }
    val fontMetrics = remember(textPaint) { textPaint.fontMetrics }
    val cellHeight = remember(fontMetrics) {
        (fontMetrics.descent - fontMetrics.ascent + fontMetrics.leading + 2f).coerceAtLeast(16f)
    }

    // Auto-scroll back to bottom when new output arrives and user isn't scrolled way up
    LaunchedEffect(snapshot.revision) {
        if (snapshot.inAltScreen) {
            scrollOffsetLines = 0f
        } else if (scrollOffsetLines < 2f) {
            scrollOffsetLines = 0f
        }
    }

    fun sendKeyChar(ch: Char) {
        if (ctrlSticky) {
            val upper = ch.uppercaseChar()
            if (upper in 'A'..'Z') {
                onSendRawBytes(byteArrayOf((upper.code - 'A'.code + 1).toByte()))
                ctrlSticky = false
                return
            }
        }
        val prefix = if (altSticky) "\u001B" else ""
        altSticky = false
        ctrlSticky = false
        onSendInput(prefix + ch)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF06080C))
            .imePadding()
    ) {
        // Top Terminal Session Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(LinxColors.Surface)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(
                            if (isRunning) LinxColors.Emerald else LinxColors.Rose,
                            shape = RoundedCornerShape(99.dp)
                        )
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "$shellLabel · ${snapshot.cols}×${snapshot.rows}",
                    color = LinxColors.TextPrimary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = if (rawMode) LinxColors.Cyan.copy(alpha = 0.18f) else LinxColors.SurfaceElevated,
                    border = BorderStroke(1.dp, if (rawMode) LinxColors.Cyan else LinxColors.Border),
                    modifier = Modifier.clickable {
                        rawMode = !rawMode
                        if (rawMode) {
                            runCatching { rawFocusRequester.requestFocus() }
                            keyboardController?.show()
                        }
                    }
                ) {
                    Text(
                        text = if (rawMode) "TUI" else "LINE",
                        color = if (rawMode) LinxColors.Cyan else LinxColors.TextSecondary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                    )
                }
                IconButton(
                    onClick = {
                        rawMode = true
                        runCatching { rawFocusRequester.requestFocus() }
                        keyboardController?.show()
                    },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(Icons.Rounded.Keyboard, "Keyboard", tint = LinxColors.Cyan, modifier = Modifier.size(17.dp))
                }
                IconButton(
                    onClick = { clipboard.setText(AnnotatedString(onCopyAll())) },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(Icons.Rounded.ContentCopy, "Copy", tint = LinxColors.TextSecondary, modifier = Modifier.size(16.dp))
                }
                IconButton(
                    onClick = onClear,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(Icons.Rounded.DeleteSweep, "Clear", tint = LinxColors.TextSecondary, modifier = Modifier.size(16.dp))
                }
                IconButton(
                    onClick = onRestart,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(Icons.Rounded.Refresh, "Restart", tint = LinxColors.Cyan, modifier = Modifier.size(16.dp))
                }
            }
        }

        // High-Speed 60fps VT100 2D Grid Canvas + Invisible Raw IME Receiver
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { sz ->
                    val padPx = with(density) { 8.dp.toPx() }
                    val newCols = floor((sz.width - padPx * 2) / cellWidth).toInt().coerceIn(24, 240)
                    val newRows = floor((sz.height - padPx * 2) / cellHeight).toInt().coerceIn(8, 120)
                    if (newRows != lastRows || newCols != lastCols) {
                        lastRows = newRows
                        lastCols = newCols
                        onResize(newRows, newCols)
                    }
                }
                .clickable {
                    if (rawMode) {
                        runCatching { rawFocusRequester.requestFocus() }
                        keyboardController?.show()
                    }
                }
                .pointerInput(snapshot.inAltScreen) {
                    detectVerticalDragGestures { _, dragAmount ->
                        if (!snapshot.inAltScreen) {
                            val deltaLines = dragAmount / cellHeight
                            val maxScroll = snapshot.scrollback.size.toFloat()
                            scrollOffsetLines = (scrollOffsetLines + deltaLines).coerceIn(0f, maxScroll)
                        }
                    }
                }
        ) {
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

                        // Draw non-default backgrounds first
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

                        // Draw cursor block when viewing live screen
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

                        // Batch contiguous runs with same fg/bold for blazing-fast rendering
                        var x = 0
                        while (x < colsToDraw) {
                            val startCell = rowCells[x]
                            if (startCell.ch == ' ') {
                                x++
                                continue
                            }
                            val fg = if (startCell.inverse) startCell.bg else startCell.fg
                            val bold = startCell.bold
                            val runStart = x
                            val runBuf = StringBuilder()
                            while (x < colsToDraw) {
                                val c = rowCells[x]
                                val cFg = if (c.inverse) c.bg else c.fg
                                if (cFg != fg || c.bold != bold) break
                                runBuf.append(c.ch)
                                x++
                            }
                            textPaint.color = fg
                            textPaint.isFakeBoldText = bold
                            native.drawText(runBuf.toString(), runStart * cellWidth, baseline, textPaint)
                        }
                    }
                }
            }

            // Hidden real-time IME input sink for RAW / TUI mode
            if (rawMode) {
                BasicTextField(
                    value = rawField,
                    onValueChange = { next ->
                        val text = next.text
                        if (text.isEmpty()) {
                            // User pressed Backspace
                            onSendRawBytes(byteArrayOf(0x7F))
                        } else if (text.length > sentinel.length && text.startsWith(sentinel)) {
                            val typed = text.substring(sentinel.length)
                            for (ch in typed) {
                                if (ch == '\n') {
                                    onSendInput("\r")
                                } else {
                                    sendKeyChar(ch)
                                }
                            }
                        } else if (text != sentinel) {
                            for (ch in text) {
                                if (ch == '\n') onSendInput("\r") else sendKeyChar(ch)
                            }
                        }
                        rawField = TextFieldValue(sentinel, TextRange(1))
                    },
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Default
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { onSendInput("\r") },
                        onSend = { onSendInput("\r") },
                        onGo = { onSendInput("\r") }
                    ),
                    modifier = Modifier
                        .size(1.dp)
                        .alpha(0f)
                        .focusRequester(rawFocusRequester)
                )
            }
        }

        // Tactile Extra Keys Bar (works in BOTH RAW TUI and LINE mode!)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(LinxColors.Surface)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ExtraKeyChip("ESC") { onSendRawBytes(byteArrayOf(0x1B)) }
            ExtraKeyChip("TAB") { onSendRawBytes(byteArrayOf(0x09)) }
            ExtraKeyChip("CTRL", active = ctrlSticky) { ctrlSticky = !ctrlSticky }
            ExtraKeyChip("ALT", active = altSticky) { altSticky = !altSticky }
            ExtraKeyChip("^C", accent = LinxColors.Rose) { onSendRawBytes(byteArrayOf(0x03)) }
            ExtraKeyChip("^D") { onSendRawBytes(byteArrayOf(0x04)) }
            ExtraKeyChip("^Z") { onSendRawBytes(byteArrayOf(0x1A)) }
            ExtraKeyChip("ENTER", accent = LinxColors.Emerald) { onSendInput("\r") }
            ExtraKeyChip("/") { if (rawMode) onSendInput("/") else lineCommandText += "/" }
            ExtraKeyChip("-") { if (rawMode) onSendInput("-") else lineCommandText += "-" }
            ExtraKeyChip("|") { if (rawMode) onSendInput("|") else lineCommandText += "|" }
            ExtraKeyChip("↑") { onSendInput("\u001B[A") }
            ExtraKeyChip("↓") { onSendInput("\u001B[B") }
            ExtraKeyChip("←") { onSendInput("\u001B[D") }
            ExtraKeyChip("→") { onSendInput("\u001B[C") }
            ExtraKeyChip("PGUP") { onSendInput("\u001B[5~") }
            ExtraKeyChip("PGDN") { onSendInput("\u001B[6~") }
        }

        // Optional Line-Edit Dock (when user toggles LINE mode)
        if (!rawMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(LinxColors.SurfaceElevated)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$",
                    color = LinxColors.Cyan,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                Spacer(modifier = Modifier.width(8.dp))
                Box(modifier = Modifier.weight(1f)) {
                    if (lineCommandText.isEmpty()) {
                        Text(
                            text = "Mode baris • ketik perintah lalu kirim...",
                            color = LinxColors.TextSecondary.copy(alpha = 0.7f),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp
                        )
                    }
                    BasicTextField(
                        value = lineCommandText,
                        onValueChange = { next ->
                            if (next.endsWith("\n")) {
                                onSendInput(next.removeSuffix("\n") + "\r")
                                lineCommandText = ""
                            } else {
                                lineCommandText = next
                            }
                        },
                        singleLine = true,
                        textStyle = TextStyle(
                            color = LinxColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp
                        ),
                        cursorBrush = SolidColor(LinxColors.Cyan),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                onSendInput(lineCommandText + "\r")
                                lineCommandText = ""
                            }
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = LinxColors.Cyan,
                    modifier = Modifier.clickable {
                        onSendInput(lineCommandText + "\r")
                        lineCommandText = ""
                    }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "Run",
                        tint = LinxColors.Bg,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp).size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ExtraKeyChip(
    label: String,
    active: Boolean = false,
    accent: Color = LinxColors.Cyan,
    onClick: () -> Unit
) {
    val bg = if (active) accent.copy(alpha = 0.25f) else LinxColors.SurfaceElevated
    val border = if (active) accent else LinxColors.Border
    val textColor = if (active) accent else LinxColors.TextPrimary

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bg,
        border = BorderStroke(1.dp, border),
        modifier = Modifier.clickable { onClick() }
    ) {
        Text(
            text = label,
            color = textColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}
