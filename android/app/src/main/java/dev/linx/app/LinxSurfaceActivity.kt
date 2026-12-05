package dev.linx.app

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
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
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.linx.app.input.InputMode
import dev.linx.app.input.LinxTrackpadController
import dev.linx.app.input.MouseButton
import dev.linx.app.input.PointerEventOut
import dev.linx.app.input.TouchPoint
import dev.linx.app.nativebridge.LinxSurfaceBridge
import dev.linx.app.runtime.LinxEnvironment
import dev.linx.app.ui.theme.LinxColors
import dev.linx.app.ui.theme.LinxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

data class X11WindowInfo(
    val id: Int,
    val active: Boolean,
    val title: String
)

/**
 * Fullscreen Single-App Display Surface (Parallel Space experience).
 * Blits live X11 framebuffer ($LINX_HOME/tmp/fb/Xvfb_screen0) at 60fps via JNI mmap -> ANativeWindow,
 * forwards Laptop Trackpad & IME events to linx-wm via Unix datagram socket (< 0.1ms),
 * and provides a live Running Apps Switcher without any desktop clutter.
 */
class LinxSurfaceActivity : ComponentActivity() {

    companion object {
        const val EXTRA_APP_ID = "app_id"
        const val EXTRA_APP_NAME = "app_name"
        const val EXTRA_EXEC_CMD = "exec_cmd"
        const val EXTRA_PROFILE_W = "profile_w"
        const val EXTRA_PROFILE_H = "profile_h"
        const val EXTRA_SENSITIVITY = "sensitivity"
        const val EXTRA_NATURAL_SCROLL = "natural_scroll"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableImmersiveFullscreen()

        val env = LinxEnvironment(applicationContext).apply { ensureDirectories() }
        val appName = intent.getStringExtra(EXTRA_APP_NAME) ?: "Display"
        val execCmd = intent.getStringExtra(EXTRA_EXEC_CMD) ?: ""
        val profileW = intent.getIntExtra(EXTRA_PROFILE_W, 1280)
        val profileH = intent.getIntExtra(EXTRA_PROFILE_H, 720)
        val sensitivity = intent.getFloatExtra(EXTRA_SENSITIVITY, 1.35f)
        val naturalScroll = intent.getBooleanExtra(EXTRA_NATURAL_SCROLL, true)
        val fbPath = File(env.tmpDir, "fb/Xvfb_screen0").absolutePath
        val inputSockPath = File(env.tmpDir, "linx_input.sock").absolutePath
        val windowsFile = File(env.tmpDir, "linx_windows.txt")

        // Auto-start embedded X11 + target Linux app if installed
        if (env.isRootfsInstalled() && env.isX11Installed()) {
            val launchScript = buildString {
                append("XPID=\$(cat /tmp/linx_xvfb.pid 2>/dev/null || true); ")
                append("if [ -z \"\$XPID\" ] || [ ! -d \"/proc/\$XPID\" ] || [ ! -f \"\${LINX_HOME}/tmp/fb/Xvfb_screen0\" ]; then linx-x11-start $profileW $profileH; sleep 0.8; fi;")
                if (execCmd.isNotBlank() && !execCmd.startsWith("builtin:")) {
                    append(" DISPLAY=:0 nohup $execCmd >/tmp/linx_app.log 2>&1 &")
                }
            }
            env.runLinuxCommandAsync(launchScript)
        }

        // Default to Landscape for crisp desktop browser layout (user can toggle Portrait anytime)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        setContent {
            LinxTheme {
                LinxSurfaceScreen(
                    activeAppName = appName,
                    fbPath = fbPath,
                    inputSockPath = inputSockPath,
                    windowsFile = windowsFile,
                    initialSensitivity = sensitivity,
                    initialNaturalScroll = naturalScroll,
                    onToggleOrientation = {
                        requestedOrientation = if (requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        }
                    },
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

    override fun onDestroy() {
        super.onDestroy()
        LinxSurfaceBridge.nativeReleaseFb()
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
    fbPath: String,
    inputSockPath: String,
    windowsFile: File,
    initialSensitivity: Float,
    initialNaturalScroll: Boolean,
    onToggleOrientation: () -> Unit,
    onGoHome: () -> Unit,
    onOpenTerminal: () -> Unit
) {
    val controller = remember {
        LinxTrackpadController(
            sensitivity = initialSensitivity,
            naturalScroll = initialNaturalScroll
        )
    }

    var renderSurfaceRef by remember { mutableStateOf<Surface?>(null) }
    var x11Active by remember { mutableStateOf(false) }
    var fbWidth by remember { mutableIntStateOf(1280) }
    var fbHeight by remember { mutableIntStateOf(720) }
    var viewWidth by remember { mutableFloatStateOf(1280f) }
    var viewHeight by remember { mutableFloatStateOf(720f) }
    var texLeft by remember { mutableFloatStateOf(0f) }
    var texTop by remember { mutableFloatStateOf(0f) }
    var texWidth by remember { mutableFloatStateOf(1280f) }
    var texHeight by remember { mutableFloatStateOf(720f) }

    var inputMode by remember { mutableStateOf(InputMode.TRACKPAD) }
    var cursorX by remember { mutableFloatStateOf(540f) }
    var cursorY by remember { mutableFloatStateOf(400f) }
    var scrollOffsetX by remember { mutableFloatStateOf(0f) }
    var scrollOffsetY by remember { mutableFloatStateOf(0f) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var isDragging by remember { mutableStateOf(false) }
    var lastEventLabel by remember { mutableStateOf("Trackpad · Hold + Tap for Right Click · 2-Finger Scroll") }
    var contextMenuPos by remember { mutableStateOf<Offset?>(null) }
    var showAppSwitcher by remember { mutableStateOf(false) }
    var showImeField by remember { mutableStateOf(false) }
    var imeText by remember { mutableStateOf("") }
    var x11Windows by remember { mutableStateOf<List<X11WindowInfo>>(emptyList()) }
    var hudActive by remember { mutableStateOf(true) }
    var hudInteractionTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(hudInteractionTick, showAppSwitcher, showImeField, x11Active) {
        hudActive = true
        if (x11Active && !showAppSwitcher && !showImeField) {
            delay(3200L)
            hudActive = false
        }
    }

    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    // 60fps X11 Framebuffer Blit Loop (JNI mmap -> TextureView Surface ANativeWindow)
    LaunchedEffect(renderSurfaceRef) {
        withContext(Dispatchers.Default) {
            var tick = 0
            while (isActive) {
                val surf = renderSurfaceRef
                if (surf != null && surf.isValid) {
                    val packed = LinxSurfaceBridge.nativeBlitXwdToSurface(fbPath, surf)
                    if (packed != 0) {
                        val w = (packed ushr 16) and 0xFFFF
                        val h = packed and 0xFFFF
                        if (!x11Active || w != fbWidth || h != fbHeight) {
                            x11Active = true
                            fbWidth = w
                            fbHeight = h
                        }
                    } else if (x11Active) {
                        x11Active = false
                    }
                }
                if (tick % 30 == 0) {
                    x11Windows = readWindowsManifest(windowsFile)
                }
                tick++
                delay(16L)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            LinxSurfaceBridge.nativeReleaseFb()
            renderSurfaceRef?.release()
            renderSurfaceRef = null
        }
    }

    LaunchedEffect(showImeField) {
        if (showImeField) {
            runCatching { focusRequester.requestFocus() }
            keyboardController?.show()
        }
    }

    fun mapToX11X(sx: Float): Int {
        val relX = (sx - texLeft) / texWidth.coerceAtLeast(1f)
        return (relX * fbWidth).roundToInt().coerceIn(0, fbWidth - 1)
    }

    fun mapToX11Y(sy: Float): Int {
        val relY = (sy - texTop) / texHeight.coerceAtLeast(1f)
        return (relY * fbHeight).roundToInt().coerceIn(0, fbHeight - 1)
    }

    fun toX11Button(btn: MouseButton): Int = when (btn) {
        MouseButton.LEFT -> 1
        MouseButton.MIDDLE -> 2
        MouseButton.RIGHT -> 3
    }

    fun handlePointerOutputs(outputs: List<PointerEventOut>) {
        for (ev in outputs) {
            when (ev) {
                is PointerEventOut.Move -> {
                    cursorX = ev.x
                    cursorY = ev.y
                    if (x11Active) {
                        LinxSurfaceBridge.sendMove(inputSockPath, mapToX11X(ev.x), mapToX11Y(ev.y))
                    }
                }
                is PointerEventOut.Click -> {
                    cursorX = ev.x
                    cursorY = ev.y
                    if (x11Active) {
                        LinxSurfaceBridge.sendMove(inputSockPath, mapToX11X(ev.x), mapToX11Y(ev.y))
                        LinxSurfaceBridge.sendClick(inputSockPath, toX11Button(ev.button))
                    }
                    when (ev.button) {
                        MouseButton.LEFT -> {
                            contextMenuPos = null
                            lastEventLabel = "Left Click @ (${mapToX11X(ev.x)}, ${mapToX11Y(ev.y)})"
                        }
                        MouseButton.RIGHT -> {
                            if (!x11Active) contextMenuPos = Offset(ev.x, ev.y)
                            lastEventLabel = "Right Click (Klik Kanan!)"
                        }
                        MouseButton.MIDDLE -> {
                            lastEventLabel = "Middle Click (Tab Baru)"
                        }
                    }
                }
                is PointerEventOut.ButtonDown -> {
                    isDragging = true
                    if (x11Active) {
                        LinxSurfaceBridge.sendMove(inputSockPath, mapToX11X(ev.x), mapToX11Y(ev.y))
                        LinxSurfaceBridge.sendButtonDown(inputSockPath, toX11Button(ev.button))
                    }
                    lastEventLabel = "Drag Start (${ev.button.name})"
                }
                is PointerEventOut.ButtonUp -> {
                    if (isDragging) {
                        isDragging = false
                        if (x11Active) {
                            LinxSurfaceBridge.sendButtonUp(inputSockPath, toX11Button(ev.button))
                        }
                        lastEventLabel = "Drag End"
                    }
                }
                is PointerEventOut.Scroll -> {
                    if (x11Active) {
                        if (ev.dy > 4f) LinxSurfaceBridge.sendClick(inputSockPath, 4)
                        else if (ev.dy < -4f) LinxSurfaceBridge.sendClick(inputSockPath, 5)
                        if (ev.dx > 6f) LinxSurfaceBridge.sendClick(inputSockPath, 6)
                        else if (ev.dx < -6f) LinxSurfaceBridge.sendClick(inputSockPath, 7)
                    } else {
                        scrollOffsetX = (scrollOffsetX + ev.dx).coerceIn(-400f, 400f)
                        scrollOffsetY = (scrollOffsetY + ev.dy).coerceIn(-800f, 800f)
                    }
                    lastEventLabel = "2-Finger Scroll (dx=${ev.dx.roundToInt()}, dy=${ev.dy.roundToInt()})"
                }
                is PointerEventOut.PinchZoom -> {
                    zoomScale = (zoomScale + ev.delta).coerceIn(0.5f, 3.0f)
                    if (x11Active) {
                        val key = if (ev.delta > 0f) '+'.code else '-'.code
                        LinxSurfaceBridge.sendKeySym(inputSockPath, key, 2) // Ctrl + +/-
                    }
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
                viewWidth = sz.width.toFloat()
                viewHeight = sz.height.toFloat()
                controller.updateSurfaceSize(viewWidth, viewHeight)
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
        // Hardware GPU TextureView (renders inside Compose tree — zero SurfaceView Z-order black cover!)
        val fbAspect = (fbWidth.toFloat() / fbHeight.toFloat().coerceAtLeast(1f)).coerceIn(0.4f, 3.0f)
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).apply {
                    isOpaque = true
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                            renderSurfaceRef?.release()
                            renderSurfaceRef = Surface(st)
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            renderSurfaceRef?.release()
                            renderSurfaceRef = null
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                }
            },
            modifier = Modifier
                .align(Alignment.Center)
                .aspectRatio(fbAspect, matchHeightConstraintsFirst = viewWidth > viewHeight)
                .onGloballyPositioned { coords ->
                    val pos = coords.positionInRoot()
                    texLeft = pos.x
                    texTop = pos.y
                    texWidth = coords.size.width.toFloat().coerceAtLeast(1f)
                    texHeight = coords.size.height.toFloat().coerceAtLeast(1f)
                }
        )

        // Interactive Grid (when X11 not running) + Crisp Laptop Pointer Cursor Overlay (always!)
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (!x11Active) {
                val spacing = (56f * zoomScale).coerceIn(24f, 140f)
                val startX = scrollOffsetX % spacing
                val startY = scrollOffsetY % spacing

                var gx = startX
                while (gx < size.width) {
                    drawLine(Color(0xFF152032), Offset(gx, 0f), Offset(gx, size.height), strokeWidth = 1f)
                    gx += spacing
                }
                var gy = startY
                while (gy < size.height) {
                    drawLine(Color(0xFF152032), Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1f)
                    gy += spacing
                }
            }

            if (isDragging) {
                drawCircle(
                    color = LinxColors.Cyan.copy(alpha = 0.25f),
                    radius = 28f,
                    center = Offset(cursorX, cursorY)
                )
            }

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

        // Top Telemetry Pill (auto-minimized when X11 is live)
        if (!x11Active) {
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
                        Text(activeAppName, color = LinxColors.Cyan, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "• ${if (inputMode == InputMode.TRACKPAD) "Laptop Trackpad" else "Direct Touch"} • X11 Standby",
                            color = LinxColors.TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(lastEventLabel, color = LinxColors.TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            }
        }

        // Demo Right-Click Context Menu (when X11 isn't running)
        contextMenuPos?.let { pos ->
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = LinxColors.SurfaceElevated),
                border = BorderStroke(1.dp, LinxColors.Cyan.copy(alpha = 0.5f)),
                modifier = Modifier
                    .offset {
                        IntOffset(
                            pos.x.roundToInt().coerceIn(16, (viewWidth - 220f).roundToInt().coerceAtLeast(16)),
                            pos.y.roundToInt().coerceIn(80, (viewHeight - 200f).roundToInt().coerceAtLeast(80))
                        )
                    }
                    .width(200.dp)
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text("Klik Kanan Sukses!", color = LinxColors.Emerald, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Tutup Menu",
                        color = LinxColors.TextPrimary,
                        fontSize = 12.sp,
                        modifier = Modifier.fillMaxWidth().clickable { contextMenuPos = null }.padding(vertical = 6.dp)
                    )
                }
            }
        }

        // Android IME Input Bridge -> X11 XTest KeySyms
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
                        onValueChange = { next ->
                            if (next.length > imeText.length) {
                                val added = next.substring(imeText.length)
                                for (ch in added) {
                                    val sym = if (ch == '\n') 0xFF0D else ch.code
                                    LinxSurfaceBridge.sendKeySym(inputSockPath, sym, 0)
                                }
                            } else if (next.length < imeText.length) {
                                LinxSurfaceBridge.sendKeySym(inputSockPath, 0xFF08, 0) // BackSpace
                            }
                            imeText = next
                            lastEventLabel = "IME -> X11: \"$next\""
                        },
                        textStyle = TextStyle(color = LinxColors.TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 14.sp),
                        cursorBrush = SolidColor(LinxColors.Cyan),
                        modifier = Modifier.weight(1f).focusRequester(focusRequester)
                    )
                    Text(
                        text = "ENTER",
                        color = LinxColors.Emerald,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clickable {
                                LinxSurfaceBridge.sendKeySym(inputSockPath, 0xFF0D, 0)
                                imeText = ""
                            }
                            .padding(horizontal = 8.dp)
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
                            .padding(horizontal = 6.dp)
                    )
                }
            }
        }

        // Parallel-Space Running Apps Switcher (Shows LIVE X11 Windows + Terminal + Home!)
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
                        text = "SWITCH RUNNING APP (${x11Windows.size} X11 WINDOWS)",
                        color = LinxColors.Cyan,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    x11Windows.forEach { win ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (win.active) LinxColors.Cyan.copy(alpha = 0.16f) else LinxColors.SurfaceElevated,
                            border = BorderStroke(1.dp, if (win.active) LinxColors.Cyan else LinxColors.Border),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp)
                                .clickable {
                                    LinxSurfaceBridge.focusWindow(inputSockPath, win.id)
                                    showAppSwitcher = false
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(win.title, color = LinxColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                IconButton(
                                    onClick = { LinxSurfaceBridge.closeWindow(inputSockPath, win.id) },
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(Icons.Rounded.Close, "Tutup", tint = LinxColors.Rose, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = LinxColors.SurfaceElevated,
                            modifier = Modifier.weight(1f).clickable {
                                showAppSwitcher = false
                                onOpenTerminal()
                            }
                        ) {
                            Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Terminal, null, tint = LinxColors.TerminalGreen, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Terminal", color = LinxColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = LinxColors.SurfaceElevated,
                            modifier = Modifier.weight(1f).clickable {
                                showAppSwitcher = false
                                onGoHome()
                            }
                        ) {
                            Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Home, null, tint = LinxColors.Cyan, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Linx Home", color = LinxColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }

        // Sleek Auto-Fade Floating Control Pill
        val pillAlpha = if (hudActive) 0.92f else 0.28f
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = LinxColors.Surface.copy(alpha = pillAlpha),
            border = BorderStroke(0.8.dp, LinxColors.Border.copy(alpha = pillAlpha)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 18.dp)
                .clickable { hudInteractionTick++ }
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
                    hudInteractionTick++
                    inputMode = if (inputMode == InputMode.TRACKPAD) InputMode.DIRECT_TOUCH else InputMode.TRACKPAD
                    controller.mode = inputMode
                    lastEventLabel = if (inputMode == InputMode.TRACKPAD) "Trackpad" else "Direct Touch"
                }
                PillAction(icon = Icons.Rounded.Keyboard, label = "Keys", highlighted = showImeField) {
                    hudInteractionTick++
                    showImeField = !showImeField
                    if (!showImeField) keyboardController?.hide()
                }
                PillAction(icon = Icons.Rounded.Apps, label = "Apps", highlighted = showAppSwitcher) {
                    hudInteractionTick++
                    showAppSwitcher = !showAppSwitcher
                }
                PillAction(icon = Icons.Rounded.ScreenRotation, label = "Rotate") {
                    hudInteractionTick++
                    onToggleOrientation()
                }
                PillAction(icon = Icons.Rounded.Home, label = "Home") {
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
            Icon(icon, label, tint = if (highlighted) LinxColors.Cyan else LinxColors.TextPrimary, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(5.dp))
            Text(label, color = if (highlighted) LinxColors.Cyan else LinxColors.TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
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

private fun readWindowsManifest(file: File): List<X11WindowInfo> {
    if (!file.exists()) return emptyList()
    return runCatching {
        file.readLines().mapNotNull { line ->
            val parts = line.split('|', limit = 3)
            if (parts.size < 3) return@mapNotNull null
            val id = parts[0].toIntOrNull() ?: return@mapNotNull null
            X11WindowInfo(id = id, active = parts[1] == "1", title = parts[2])
        }
    }.getOrDefault(emptyList())
}
