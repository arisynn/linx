package dev.linx.app

import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.linx.app.input.InputMode
import dev.linx.app.input.LinxTrackpadController
import dev.linx.app.input.MouseButton
import dev.linx.app.input.PointerEventOut
import dev.linx.app.input.TouchPoint
import dev.linx.app.ui.theme.LinxColors
import dev.linx.app.ui.theme.LinxTheme
import kotlin.math.roundToInt

/**
 * Fullscreen Single-App Display Surface (Parallel Space experience).
 * Hosts the Precision Laptop Trackpad controller, Floating Control Pill,
 * Running Apps Switcher, and (in Milestone 3+) the embedded X11 Lorie SurfaceView.
 */
class LinxSurfaceActivity : ComponentActivity() {

    companion object {
        const val EXTRA_APP_ID = "app_id"
        const val EXTRA_APP_NAME = "app_name"
        const val EXTRA_SENSITIVITY = "sensitivity"
        const val EXTRA_NATURAL_SCROLL = "natural_scroll"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableImmersiveFullscreen()

        val appName = intent.getStringExtra(EXTRA_APP_NAME) ?: "Linx Surface"
        val sensitivity = intent.getFloatExtra(EXTRA_SENSITIVITY, 1.35f)
        val naturalScroll = intent.getBooleanExtra(EXTRA_NATURAL_SCROLL, true)

        setContent {
            LinxTheme {
                LinxSurfaceScreen(
                    activeAppName = appName,
                    initialSensitivity = sensitivity,
                    initialNaturalScroll = naturalScroll,
                    onGoHome = { finish() },
                    onOpenTerminal = {
                        val intent = Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            putExtra(MainActivity.EXTRA_OPEN_TAB, 1)
                        }
                        startActivity(intent)
                        finish()
                    }
                )
            }
        }
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun LinxSurfaceScreen(
    activeAppName: String,
    initialSensitivity: Float,
    initialNaturalScroll: Boolean,
    onGoHome: () -> Unit,
    onOpenTerminal: () -> Unit
) {
    val controller = remember {
        LinxTrackpadController(
            sensitivity = initialSensitivity,
            naturalScroll = initialNaturalScroll
        )
    }

    var inputMode by remember { mutableStateOf(InputMode.TRACKPAD) }
    var cursorX by remember { mutableFloatStateOf(540f) }
    var cursorY by remember { mutableFloatStateOf(400f) }
    var scrollOffsetX by remember { mutableFloatStateOf(0f) }
    var scrollOffsetY by remember { mutableFloatStateOf(0f) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var isDragging by remember { mutableStateOf(false) }
    var lastEventLabel by remember { mutableStateOf("Trackpad siap • 1f geser/tap • Tahan 1f + ketuk = Klik Kanan • 2f scroll/pinch") }
    var contextMenuPos by remember { mutableStateOf<Offset?>(null) }
    var showAppSwitcher by remember { mutableStateOf(false) }
    var showImeField by remember { mutableStateOf(false) }
    var imeText by remember { mutableStateOf("") }
    val eventHistory = remember { mutableStateListOf<String>() }

    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(showImeField) {
        if (showImeField) {
            focusRequester.requestFocus()
            keyboardController?.show()
        }
    }

    fun recordEvent(label: String) {
        lastEventLabel = label
        eventHistory.add(0, label)
        if (eventHistory.size > 6) eventHistory.removeAt(eventHistory.lastIndex)
    }

    fun handlePointerOutputs(outputs: List<PointerEventOut>) {
        for (ev in outputs) {
            when (ev) {
                is PointerEventOut.Move -> {
                    cursorX = ev.x
                    cursorY = ev.y
                }
                is PointerEventOut.Click -> {
                    cursorX = ev.x
                    cursorY = ev.y
                    when (ev.button) {
                        MouseButton.LEFT -> {
                            contextMenuPos = null
                            recordEvent("Left Click @ (${ev.x.roundToInt()}, ${ev.y.roundToInt()})")
                        }
                        MouseButton.RIGHT -> {
                            contextMenuPos = Offset(ev.x, ev.y)
                            recordEvent("Right Click (2-Finger Tap) → Context Menu")
                        }
                        MouseButton.MIDDLE -> {
                            recordEvent("Middle Click (3-Finger Tap) → Open in New Tab")
                        }
                    }
                }
                is PointerEventOut.ButtonDown -> {
                    isDragging = true
                    recordEvent("Drag Start (${ev.button.name})")
                }
                is PointerEventOut.ButtonUp -> {
                    if (isDragging) {
                        isDragging = false
                        recordEvent("Drag End")
                    }
                }
                is PointerEventOut.Scroll -> {
                    scrollOffsetX = (scrollOffsetX + ev.dx).coerceIn(-400f, 400f)
                    scrollOffsetY = (scrollOffsetY + ev.dy).coerceIn(-800f, 800f)
                    lastEventLabel = "2-Finger Scroll (dx=${ev.dx.roundToInt()}, dy=${ev.dy.roundToInt()})"
                }
                is PointerEventOut.PinchZoom -> {
                    zoomScale = (zoomScale + ev.delta).coerceIn(0.5f, 3.0f)
                    lastEventLabel = String.format("Pinch Zoom (%.2fx)", zoomScale)
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF070A10))
            .onSizeChanged { sz ->
                controller.updateSurfaceSize(sz.width.toFloat(), sz.height.toFloat())
                cursorX = controller.cursorX
                cursorY = controller.cursorY
            }
            .pointerInteropFilter { motion ->
                val activePoints = extractTouchPoints(motion)
                val outputs = when (motion.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                        controller.onDown(activePoints, motion.eventTime)
                    MotionEvent.ACTION_MOVE ->
                        controller.onMove(activePoints)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                        val upId = motion.getPointerId(motion.actionIndex)
                        val remaining = if (motion.actionMasked == MotionEvent.ACTION_CANCEL) {
                            emptyList()
                        } else {
                            activePoints.filter { it.id != upId }
                        }
                        controller.onUp(remaining, motion.eventTime)
                    }
                    else -> emptyList()
                }
                handlePointerOutputs(outputs)
                true
            }
    ) {
        // Interactive Surface Grid & Live Cursor Canvas (replaced by Lorie X11 SurfaceView in M3)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val spacing = (56f * zoomScale).coerceIn(24f, 140f)
            val startX = scrollOffsetX % spacing
            val startY = scrollOffsetY % spacing

            var gx = startX
            while (gx < size.width) {
                drawLine(
                    color = Color(0xFF152032),
                    start = Offset(gx, 0f),
                    end = Offset(gx, size.height),
                    strokeWidth = 1f
                )
                gx += spacing
            }
            var gy = startY
            while (gy < size.height) {
                drawLine(
                    color = Color(0xFF152032),
                    start = Offset(0f, gy),
                    end = Offset(size.width, gy),
                    strokeWidth = 1f
                )
                gy += spacing
            }

            // Highlight ring when dragging
            if (isDragging) {
                drawCircle(
                    color = LinxColors.Cyan.copy(alpha = 0.25f),
                    radius = 28f,
                    center = Offset(cursorX, cursorY)
                )
            }

            // Crisp Laptop Pointer Cursor
            val cursorPath = Path().apply {
                moveTo(cursorX, cursorY)
                lineTo(cursorX, cursorY + 34f)
                lineTo(cursorX + 9f, cursorY + 26f)
                lineTo(cursorX + 16f, cursorY + 39f)
                lineTo(cursorX + 21f, cursorY + 36f)
                lineTo(cursorX + 14f, cursorY + 23f)
                lineTo(cursorX + 25f, cursorY + 23f)
                close()
            }
            drawPath(cursorPath, color = Color.White)
            drawPath(cursorPath, color = Color(0xFF0A0D12), style = Stroke(width = 2.5f))
        }

        // Top Telemetry Pill
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = LinxColors.Surface.copy(alpha = 0.88f),
            border = BorderStroke(1.dp, LinxColors.Border),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 18.dp, start = 16.dp, end = 16.dp)
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = activeAppName,
                        color = LinxColors.Cyan,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "• ${if (inputMode == InputMode.TRACKPAD) "Laptop Trackpad" else "Direct Touch"} • ${String.format("%.1fx", zoomScale)}",
                        color = LinxColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = lastEventLabel,
                    color = LinxColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }
        }

        // Simulated Right-Click Context Menu at Cursor
        contextMenuPos?.let { pos ->
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = LinxColors.SurfaceElevated),
                border = BorderStroke(1.dp, LinxColors.Cyan.copy(alpha = 0.5f)),
                modifier = Modifier
                    .offset {
                        IntOffset(
                            pos.x.roundToInt().coerceAtLeast(16),
                            pos.y.roundToInt().coerceAtLeast(80)
                        )
                    }
                    .width(190.dp)
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    Text("Context Menu (2-Finger Tap)", color = LinxColors.Cyan, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Open Link in Firefox",
                        color = LinxColors.TextPrimary,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                contextMenuPos = null
                                recordEvent("linx-open → Firefox handoff ready")
                            }
                            .padding(vertical = 6.dp)
                    )
                    Text(
                        text = "Close Menu",
                        color = LinxColors.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { contextMenuPos = null }
                            .padding(vertical = 6.dp)
                    )
                }
            }
        }

        // Soft Keyboard Input Bar (when toggled from Floating Pill)
        if (showImeField) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = LinxColors.SurfaceElevated,
                border = BorderStroke(1.dp, LinxColors.Cyan),
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth(0.88f)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BasicTextField(
                        value = imeText,
                        onValueChange = {
                            imeText = it
                            lastEventLabel = "IME Key Input: \"$it\""
                        },
                        textStyle = TextStyle(
                            color = LinxColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp
                        ),
                        cursorBrush = SolidColor(LinxColors.Cyan),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focusRequester)
                    )
                    Text(
                        text = "TUTUP",
                        color = LinxColors.Cyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clickable {
                                keyboardController?.hide()
                                showImeField = false
                            }
                            .padding(horizontal = 8.dp)
                    )
                }
            }
        }

        // Parallel-Space App Switcher Overlay
        if (showAppSwitcher) {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = LinxColors.Surface.copy(alpha = 0.96f)),
                border = BorderStroke(1.dp, LinxColors.Border),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 86.dp, start = 20.dp, end = 20.dp)
                    .fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "SWITCH RUNNING APP (PARALLEL SPACE)",
                        color = LinxColors.Cyan,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = LinxColors.SurfaceElevated,
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    showAppSwitcher = false
                                    onOpenTerminal()
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Terminal, null, tint = LinxColors.TerminalGreen, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Terminal", color = LinxColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = LinxColors.SurfaceElevated,
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    showAppSwitcher = false
                                    onGoHome()
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Home, null, tint = LinxColors.Cyan, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Linx Home", color = LinxColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }

        // Sleek Floating Control Pill (Bottom Center)
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = LinxColors.Surface.copy(alpha = 0.92f),
            border = BorderStroke(1.dp, LinxColors.Border),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 20.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PillAction(
                    icon = if (inputMode == InputMode.TRACKPAD) Icons.Rounded.Mouse else Icons.Rounded.TouchApp,
                    label = if (inputMode == InputMode.TRACKPAD) "Trackpad" else "Touch",
                    highlighted = true
                ) {
                    inputMode = if (inputMode == InputMode.TRACKPAD) InputMode.DIRECT_TOUCH else InputMode.TRACKPAD
                    controller.mode = inputMode
                    recordEvent("Mode -> ${inputMode.name}")
                }
                PillAction(
                    icon = Icons.Rounded.Keyboard,
                    label = "IME"
                ) {
                    showImeField = !showImeField
                    if (showImeField) keyboardController?.show() else keyboardController?.hide()
                }
                PillAction(
                    icon = Icons.Rounded.Apps,
                    label = "Apps",
                    highlighted = showAppSwitcher
                ) {
                    showAppSwitcher = !showAppSwitcher
                }
                PillAction(
                    icon = Icons.Rounded.Home,
                    label = "Home"
                ) {
                    onGoHome()
                }
            }
        }
    }
}

@Composable
private fun PillAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (highlighted) LinxColors.Cyan.copy(alpha = 0.18f) else Color.Transparent,
        modifier = Modifier.clickable { onClick() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (highlighted) LinxColors.Cyan else LinxColors.TextPrimary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = label,
                color = if (highlighted) LinxColors.Cyan else LinxColors.TextPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

private fun extractTouchPoints(event: MotionEvent): List<TouchPoint> {
    val count = event.pointerCount
    val list = ArrayList<TouchPoint>(count)
    for (i in 0 until count) {
        list.add(TouchPoint(event.getPointerId(i), event.getX(i), event.getY(i)))
    }
    return list
}
