package dev.linx.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.linx.app.terminal.TerminalLine
import dev.linx.app.ui.theme.LinxColors

@Composable
fun TerminalScreen(
    lines: List<TerminalLine>,
    isRunning: Boolean,
    shellLabel: String,
    onSendInput: (String) -> Unit,
    onSendRawBytes: (ByteArray) -> Unit,
    onClear: () -> Unit,
    onRestart: () -> Unit,
    onCopyAll: () -> String
) {
    val listState = rememberLazyListState()
    val clipboard = LocalClipboardManager.current

    var commandText by remember { mutableStateOf("") }
    var ctrlSticky by remember { mutableStateOf(false) }
    var altSticky by remember { mutableStateOf(false) }

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) {
            listState.animateScrollToItem(lines.lastIndex)
        }
    }

    fun dispatchCommand(cmd: String) {
        if (ctrlSticky && cmd.length == 1) {
            val upper = cmd[0].uppercaseChar()
            if (upper in 'A'..'Z') {
                val ctrlByte = (upper.code - 'A'.code + 1).toByte()
                onSendRawBytes(byteArrayOf(ctrlByte))
                ctrlSticky = false
                return
            }
        }
        val prefix = if (altSticky) "\u001B" else ""
        altSticky = false
        ctrlSticky = false
        onSendInput(prefix + cmd + "\n")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF06080C))
            .imePadding()
    ) {
        // Top Terminal Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(LinxColors.Surface)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusBadge(
                    text = if (isRunning) "LIVE" else "EXITED",
                    color = if (isRunning) LinxColors.Emerald else LinxColors.Rose
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = shellLabel,
                    color = LinxColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace
                )
            }
            Row {
                IconButton(
                    onClick = { clipboard.setText(AnnotatedString(onCopyAll())) },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = "Copy Output",
                        tint = LinxColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(
                    onClick = onClear,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteSweep,
                        contentDescription = "Clear",
                        tint = LinxColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(
                    onClick = onRestart,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Restart Shell",
                        tint = LinxColors.Cyan,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        // Terminal Output Viewport
        SelectionContainer(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize()
            ) {
                items(lines, key = { it.id }) { line ->
                    val annotated = remember(line) {
                        buildAnnotatedString {
                            for (span in line.spans) {
                                withStyle(
                                    SpanStyle(
                                        color = Color(span.fgColorArgb),
                                        fontWeight = if (span.bold) FontWeight.Bold else FontWeight.Normal
                                    )
                                ) {
                                    append(span.text)
                                }
                            }
                        }
                    }
                    Text(
                        text = annotated,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp
                    )
                }
            }
        }

        // Extra Keys Bar (Termux-inspired tactile keys)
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
            ExtraKeyChip("/") { commandText += "/" }
            ExtraKeyChip("-") { commandText += "-" }
            ExtraKeyChip("|") { commandText += "|" }
            ExtraKeyChip("↑") { onSendInput("\u001B[A") }
            ExtraKeyChip("↓") { onSendInput("\u001B[B") }
            ExtraKeyChip("←") { onSendInput("\u001B[D") }
            ExtraKeyChip("→") { onSendInput("\u001B[C") }
        }

        // Command Input Dock (works seamlessly with Android IME)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(LinxColors.SurfaceElevated)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (ctrlSticky) "CTRL>" else "$",
                color = if (ctrlSticky) LinxColors.Amber else LinxColors.Cyan,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )
            Spacer(modifier = Modifier.width(8.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (commandText.isEmpty()) {
                    Text(
                        text = "Ketik perintah (uname -a, ls, id, env)...",
                        color = LinxColors.TextSecondary.copy(alpha = 0.7f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp
                    )
                }
                BasicTextField(
                    value = commandText,
                    onValueChange = { next ->
                        if (next.endsWith("\n")) {
                            val clean = next.removeSuffix("\n")
                            dispatchCommand(clean)
                            commandText = ""
                        } else {
                            commandText = next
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
                            dispatchCommand(commandText)
                            commandText = ""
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
                    dispatchCommand(commandText)
                    commandText = ""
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
