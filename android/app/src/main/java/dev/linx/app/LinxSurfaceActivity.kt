package dev.linx.app

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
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
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardHide
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
import dev.linx.app.nativebridge.LinxAudioBridge
import dev.linx.app.nativebridge.LinxSurfaceBridge
import dev.linx.app.runtime.LinxEnvironment
import dev.linx.app.terminal.TerminalInputView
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
 * Fullscreen Single-App Display Surface.
 * - Hardware TextureView + ARM64 NEON dirty-hash JNI blitter (60fps active, 0% CPU idle).
 * - Isolated touch layer so bottom HUD buttons, Keyboard, App Switcher, and Rotate NEVER get swallowed.
 * - Native TerminalInputView (IME_FLAG_NO_FULLSCREEN) + Desktop Browser Shortcut Strip for X11 typing.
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

    private var currentExecCmd: String = ""
    private var currentProfileW: Int = 1600
    private var currentProfileH: Int = 720

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableImmersiveFullscreen()

        val env = LinxEnvironment(applicationContext).apply { syncBundledAssets() }
        LinxAudioBridge.nativeStartAudioServer(File(env.tmpDir, "linx_audio.sock").absolutePath)
        LinxAudioBridge.nativeStartMicServer(File(env.tmpDir, "linx_mic.sock").absolutePath)
        val appName = intent.getStringExtra(EXTRA_APP_NAME) ?: "Display"
        currentExecCmd = intent.getStringExtra(EXTRA_EXEC_CMD) ?: ""
        currentProfileW = intent.getIntExtra(EXTRA_PROFILE_W, 1600)
        currentProfileH = intent.getIntExtra(EXTRA_PROFILE_H, 720)
        val sensitivity = intent.getFloatExtra(EXTRA_SENSITIVITY, 1.35f)
        val naturalScroll = intent.getBooleanExtra(EXTRA_NATURAL_SCROLL, true)
        val fbPath = File(env.tmpDir, "fb/Xvfb_screen0").absolutePath
        val inputSockPath = File(env.tmpDir, "linx_input.sock").absolutePath
        val windowsFile = File(env.tmpDir, "linx_windows.txt")

        // Only launch on initial Activity creation (never re-spawn on screen rotation!)
        if (savedInstanceState == null) {
            startOrEnsureX11App(env, forceRestartX11 = false)
        }

        setContent {
            LinxTheme {
                LinxSurfaceScreen(
                    activeAppName = appName,
                    isExpectingWindow = currentExecCmd.isNotBlank() && !currentExecCmd.startsWith("builtin:"),
                    fbPath = fbPath,
                    inputSockPath = inputSockPath,
                    windowsFile = windowsFile,
                    profileW = currentProfileW,
                    profileH = currentProfileH,
                    initialSensitivity = sensitivity,
                    initialNaturalScroll = naturalScroll,
                    onRestartX11App = {
                        startOrEnsureX11App(env, forceRestartX11 = true)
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newCmd = intent.getStringExtra(EXTRA_EXEC_CMD) ?: ""
        val newW = intent.getIntExtra(EXTRA_PROFILE_W, currentProfileW)
        val newH = intent.getIntExtra(EXTRA_PROFILE_H, currentProfileH)
        if (newCmd != currentExecCmd || newW != currentProfileW || newH != currentProfileH) {
            currentExecCmd = newCmd
            currentProfileW = newW
            currentProfileH = newH
            val env = LinxEnvironment(applicationContext)
            startOrEnsureX11App(env, forceRestartX11 = false)
        }
    }

    private fun startOrEnsureX11App(env: LinxEnvironment, forceRestartX11: Boolean) {
        if (!env.isRootfsInstalled() || !env.isX11Installed()) return
        val script = buildString {
            if (forceRestartX11) {
                append("linx-ctl x11 restart $currentProfileW $currentProfileH; ")
            } else {
                append("linx-x11-start $currentProfileW $currentProfileH; ")
            }
            if (currentExecCmd.isNotBlank() && !currentExecCmd.startsWith("builtin:")) {
                append("DISPLAY=:0 nohup $currentExecCmd >/tmp/linx_app.log 2>&1 &")
            }
        }
        env.runLinuxCommandAsync(script)
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveFullscreen()
        val env = LinxEnvironment(applicationContext)
        val sock = File(env.tmpDir, "linx_input.sock").absolutePath
        // Release any stuck X11 mouse button from swipe-away & restore Firefox focus immediately!
        LinxSurfaceBridge.focusWindow(sock, 0)
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        enableImmersiveFullscreen()
    }

    override fun onDestroy() {
        super.onDestroy()
        LinxSurfaceBridge.nativeReleaseFb()
    }

    private fun enableImmersiveFullscreen() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (isInMultiWindowMode) {
            WindowCompat.setDecorFitsSystemWindows(window, true)
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun LinxSurfaceScreen(
    activeAppName: String,
    isExpectingWindow: Boolean,
    fbPath: String,
    inputSockPath: String,
    windowsFile: File,
    profileW: Int,
    profileH: Int,
    initialSensitivity: Float,
    initialNaturalScroll: Boolean,
    onRestartX11App: () -> Unit,
    onGoHome: () -> Unit,
    onOpenTerminal: () -> Unit
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    val inMultiWindow = (context as? Activity)?.isInMultiWindowMode == true
    val physLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    // Follow phone's current orientation naturally; never lock orientation in Split Screen / Multi-Window!
    var orientationLock by rememberSaveable { mutableIntStateOf(0) } // 0=Auto, 1=Portrait, 2=Landscape
    LaunchedEffect(orientationLock, inMultiWindow) {
        val act = context as? Activity ?: return@LaunchedEffect
        act.requestedOrientation = if (inMultiWindow) {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else {
            when (orientationLock) {
                1 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    val controller = remember {
        LinxTrackpadController(
            sensitivity = initialSensitivity,
            naturalScroll = initialNaturalScroll
        )
    }

    var renderSurfaceRef by remember { mutableStateOf<Surface?>(null) }
    var x11InputViewRef by remember { mutableStateOf<TerminalInputView?>(null) }

    var x11Active by remember { mutableStateOf(false) }
    var canvasMaxW by remember { mutableIntStateOf(maxOf(profileW, profileH).coerceIn(1200, 2048)) }
    var canvasMaxH by remember { mutableIntStateOf(maxOf(profileW, profileH).coerceIn(1200, 2048)) }
    val shortTarget = remember(profileW, profileH) { minOf(profileW, profileH).coerceIn(480, 1080) }

    var viewWidth by remember { mutableFloatStateOf(0f) }
    var viewHeight by remember { mutableFloatStateOf(0f) }
    val isLandscape = physLandscape

    // Live Keyboard-Aware & Multi-Window Auto-Responsive Viewport:
    // Width stays locked to physical orientation/window so text size NEVER jumps; height shrinks smoothly above Android IME or Split Screen!
    val vpW: Int
    val vpH: Int
    if (viewWidth > 64f && viewHeight > 64f) {
        val maxEdge = minOf(canvasMaxW, canvasMaxH).coerceAtLeast(1200)
        if (inMultiWindow) {
            val baseW = if (viewWidth > viewHeight * 1.35f) {
                minOf(1200, canvasMaxW)
            } else {
                shortTarget.coerceIn(480, canvasMaxW)
            }
            val w = (baseW / 8) * 8
            val h = (((w * (viewHeight / viewWidth)).roundToInt() / 8) * 8).coerceIn(320, canvasMaxH)
            vpW = w
            vpH = h
        } else if (physLandscape) {
            val baseW = minOf(maxOf(profileW, profileH), canvasMaxW).coerceIn(720, maxEdge)
            val w = (baseW / 8) * 8
            val h = (((w * (viewHeight / viewWidth)).roundToInt() / 8) * 8).coerceIn(320, canvasMaxH)
            vpW = w
            vpH = h
        } else {
            val w = ((shortTarget / 8) * 8).coerceIn(480, canvasMaxW)
            val h = (((w * (viewHeight / viewWidth)).roundToInt() / 8) * 8).coerceIn(320, canvasMaxH)
            vpW = w
            vpH = h
        }
    } else {
        vpW = profileW.coerceAtMost(canvasMaxW)
        vpH = profileH.coerceAtMost(canvasMaxH)
    }
    val vpWRef = remember { mutableIntStateOf(vpW) }
    val vpHRef = remember { mutableIntStateOf(vpH) }
    vpWRef.intValue = vpW
    vpHRef.intValue = vpH

    var inputMode by rememberSaveable { mutableStateOf(InputMode.TRACKPAD) }
    var cursorX by remember { mutableFloatStateOf(vpW / 2f) }
    var cursorY by remember { mutableFloatStateOf(vpH / 2f) }
    var scrollOffsetX by remember { mutableFloatStateOf(0f) }
    var scrollOffsetY by remember { mutableFloatStateOf(0f) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var isDragging by remember { mutableStateOf(false) }
    var lastEventLabel by remember { mutableStateOf("Trackpad · Hold + Tap = Right Click · 2-Finger Scroll") }
    var contextMenuPos by remember { mutableStateOf<Offset?>(null) }

    var showAppSwitcher by remember { mutableStateOf(false) }
    var keyboardVisible by remember { mutableStateOf(false) }
    var ctrlArmed by remember { mutableStateOf(false) }
    var altArmed by remember { mutableStateOf(false) }
    var sidekickOpen by remember { mutableStateOf(false) }
    var sidekickYFraction by rememberSaveable { mutableFloatStateOf(0.54f) }

    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeActuallyOpen = imeBottomPx > 0
    var seenImeOpen by remember { mutableStateOf(false) }
    LaunchedEffect(imeActuallyOpen) {
        if (imeActuallyOpen) {
            seenImeOpen = true
            keyboardVisible = true
        } else if (seenImeOpen) {
            seenImeOpen = false
            keyboardVisible = false
        }
    }

    var x11Windows by remember { mutableStateOf<List<X11WindowInfo>>(emptyList()) }
    var hudActive by remember { mutableStateOf(true) }
    var hudInteractionTick by remember { mutableIntStateOf(0) }
    var waitSeconds by remember { mutableIntStateOf(0) }

    LaunchedEffect(inputMode, x11Active, vpW, vpH, viewWidth, viewHeight) {
        controller.mode = inputMode
        if (inputMode == InputMode.TRACKPAD && x11Active) {
            controller.updateSurfaceSize(vpW.toFloat(), vpH.toFloat())
        } else if (viewWidth > 0f && viewHeight > 0f) {
            controller.updateSurfaceSize(viewWidth, viewHeight)
        }
        cursorX = controller.cursorX
        cursorY = controller.cursorY
    }

    // Push live Portrait/Landscape & Keyboard-shrunk viewport dimensions to linx-wm (debounced smoothly during IME slide)
    LaunchedEffect(vpW, vpH, x11Active, x11Windows.size) {
        if (x11Active && vpW >= 320 && vpH >= 320) {
            delay(45L)
            LinxSurfaceBridge.setViewport(inputSockPath, vpW, vpH)
        }
    }

    LaunchedEffect(hudInteractionTick, showAppSwitcher, keyboardVisible, sidekickOpen, x11Active) {
        hudActive = true
        if (x11Active && !showAppSwitcher && !keyboardVisible && !sidekickOpen) {
            delay(3600L)
            hudActive = false
        }
    }

    LaunchedEffect(x11Windows.isEmpty(), isExpectingWindow) {
        if (isExpectingWindow && x11Windows.isEmpty()) {
            waitSeconds = 0
            while (isActive && x11Windows.isEmpty()) {
                delay(1000L)
                waitSeconds++
            }
        } else {
            waitSeconds = 0
        }
    }

    // 60fps X11 Framebuffer Blit Loop (blits exact active Portrait/Landscape viewport sub-rect via ARM64 NEON)
    LaunchedEffect(renderSurfaceRef) {
        withContext(Dispatchers.Default) {
            var tick = 0
            while (isActive) {
                val surf = renderSurfaceRef
                if (surf != null && surf.isValid) {
                    val curW = vpWRef.intValue
                    val curH = vpHRef.intValue
                    val packed = LinxSurfaceBridge.nativeBlitXwdToSurface(fbPath, surf, curW, curH)
                    if (packed != 0) {
                        val cw = (packed ushr 16) and 0xFFFF
                        val ch = packed and 0xFFFF
                        if (!x11Active || cw != canvasMaxW || ch != canvasMaxH) {
                            x11Active = true
                            canvasMaxW = cw
                            canvasMaxH = ch
                        }
                    } else if (x11Active) {
                        x11Active = false
                    }
                }
                if (tick % 20 == 0) {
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

    fun sendX11Key(keysym: Int, forceMods: Int = 0) {
        var mods = forceMods
        if (ctrlArmed) mods = mods or 2
        if (altArmed) mods = mods or 4
        LinxSurfaceBridge.sendKeySym(inputSockPath, keysym, mods)
        if (ctrlArmed || altArmed) {
            ctrlArmed = false
            altArmed = false
        }
    }

    fun dispatchTerminalSequenceToX11(seq: String) {
        when (seq) {
            "\u001B[A", "\u001BOA" -> sendX11Key(0xFF52) // Up
            "\u001B[B", "\u001BOB" -> sendX11Key(0xFF54) // Down
            "\u001B[C", "\u001BOC" -> sendX11Key(0xFF53) // Right
            "\u001B[D", "\u001BOD" -> sendX11Key(0xFF51) // Left
            "\u001B[H", "\u001BOH" -> sendX11Key(0xFF50) // Home
            "\u001B[F", "\u001BOF" -> sendX11Key(0xFF57) // End
            "\u001B[5~" -> sendX11Key(0xFF55)            // PageUp
            "\u001B[6~" -> sendX11Key(0xFF56)            // PageDown
            "\u001B[3~" -> sendX11Key(0xFFFF)            // Delete
            "\u001B[Z" -> sendX11Key(0xFF09, forceMods = 1) // Shift+Tab
            "\u001B" -> sendX11Key(0xFF1B)               // Escape
            else -> {
                for (ch in seq) {
                    when (ch) {
                        '\r', '\n' -> sendX11Key(0xFF0D)
                        '\t' -> sendX11Key(0xFF09)
                        '\u007F', '\b' -> sendX11Key(0xFF08)
                        else -> if (ch.code in 0x20..0x7E) {
                            sendX11Key(ch.code)
                        }
                    }
                }
            }
        }
    }

    fun dispatchRawBytesToX11(bytes: ByteArray) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            when {
                v == 0x7F || v == 0x08 -> sendX11Key(0xFF08)
                v == 0x0D || v == 0x0A -> sendX11Key(0xFF0D)
                v == 0x09 -> sendX11Key(0xFF09)
                v == 0x1B -> sendX11Key(0xFF1B)
                v in 1..26 -> sendX11Key('a'.code + (v - 1), forceMods = 2) // Ctrl+A..Z
                v in 0x20..0x7E -> sendX11Key(v)
            }
        }
    }

    LaunchedEffect(x11InputViewRef, ctrlArmed, altArmed) {
        x11InputViewRef?.let { view ->
            view.onTextInput = { text -> dispatchTerminalSequenceToX11(text) }
            view.onRawBytes = { bytes -> dispatchRawBytesToX11(bytes) }
            view.isCtrlActive = { ctrlArmed }
            view.isAltActive = { altArmed }
            view.onConsumeOneShotModifiers = {
                ctrlArmed = false
                altArmed = false
            }
        }
    }

    LaunchedEffect(keyboardVisible, x11InputViewRef) {
        val view = x11InputViewRef ?: return@LaunchedEffect
        if (keyboardVisible) {
            delay(40L)
            view.showKeyboard()
        } else {
            view.hideKeyboard()
        }
    }

    fun mapToX11X(sx: Float): Int {
        if (inputMode == InputMode.TRACKPAD && x11Active) {
            return sx.roundToInt().coerceIn(0, vpW - 1)
        }
        val relX = sx / viewWidth.coerceAtLeast(1f)
        return (relX * vpW).roundToInt().coerceIn(0, vpW - 1)
    }

    fun mapToX11Y(sy: Float): Int {
        if (inputMode == InputMode.TRACKPAD && x11Active) {
            return sy.roundToInt().coerceIn(0, vpH - 1)
        }
        val relY = sy / viewHeight.coerceAtLeast(1f)
        return (relY * vpH).roundToInt().coerceIn(0, vpH - 1)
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
                            lastEventLabel = "Click @ (${mapToX11X(ev.x)}, ${mapToX11Y(ev.y)})"
                        }
                        MouseButton.RIGHT -> {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (!x11Active) contextMenuPos = Offset(ev.x, ev.y)
                            lastEventLabel = "Right Click"
                        }
                        MouseButton.MIDDLE -> {
                            lastEventLabel = "Middle Click"
                        }
                    }
                }
                is PointerEventOut.ButtonDown -> {
                    isDragging = true
                    if (x11Active) {
                        LinxSurfaceBridge.sendMove(inputSockPath, mapToX11X(ev.x), mapToX11Y(ev.y))
                        LinxSurfaceBridge.sendButtonDown(inputSockPath, toX11Button(ev.button))
                    }
                }
                is PointerEventOut.ButtonUp -> {
                    if (isDragging) {
                        isDragging = false
                        if (x11Active) {
                            LinxSurfaceBridge.sendButtonUp(inputSockPath, toX11Button(ev.button))
                        }
                    }
                }
                is PointerEventOut.Scroll -> {
                    if (x11Active) {
                        if (ev.dy > 3.5f) LinxSurfaceBridge.sendClick(inputSockPath, 4)
                        else if (ev.dy < -3.5f) LinxSurfaceBridge.sendClick(inputSockPath, 5)
                        if (ev.dx > 5f) LinxSurfaceBridge.sendClick(inputSockPath, 6)
                        else if (ev.dx < -5f) LinxSurfaceBridge.sendClick(inputSockPath, 7)
                    } else {
                        scrollOffsetX = (scrollOffsetX + ev.dx).coerceIn(-400f, 400f)
                        scrollOffsetY = (scrollOffsetY + ev.dy).coerceIn(-800f, 800f)
                    }
                }
                is PointerEventOut.PinchZoom -> {
                    zoomScale = (zoomScale + ev.delta).coerceIn(0.5f, 3.0f)
                    if (x11Active) {
                        val key = if (ev.delta > 0f) '+'.code else '-'.code
                        LinxSurfaceBridge.sendKeySym(inputSockPath, key, 2)
                    }
                }
            }
        }
    }

    // Root keyboard-aware Column: Display shrinks smoothly ABOVE Android Keyboard + Shortcut Strip so Telegram/Firefox input bars are NEVER hidden!
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF070A10))
            .imePadding()
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { sz ->
                    viewWidth = sz.width.toFloat()
                    viewHeight = sz.height.toFloat()
                }
        ) {
            // Hidden 1dp native Android IME receiver (IME_FLAG_NO_FULLSCREEN — zero white box in Landscape!)
            AndroidView(
                factory = { ctx ->
                    TerminalInputView(ctx).also { x11InputViewRef = it }
                },
                modifier = Modifier.size(1.dp)
            )

        // LAYER 1: Full-Bleed Edge-to-Edge Hardware GPU TextureView (Auto Portrait 720x1600 <-> Landscape 1600x720!)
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
            modifier = Modifier.fillMaxSize()
        )

        // LAYER 2: Isolated Trackpad & Direct-Touch Receiver (sits BELOW HUD controls!)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInteropFilter { motion ->
                    if (motion.actionMasked == MotionEvent.ACTION_DOWN && sidekickOpen) {
                        sidekickOpen = false
                    }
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
        )

        // LAYER 3: Standby Grid Canvas (when X11 not running; when X11 is live, use 100% native X11/Firefox cursor!)
        if (!x11Active) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val spacing = (56f * zoomScale).coerceIn(24f, 140f)
                var gx = scrollOffsetX % spacing
                while (gx < size.width) {
                    drawLine(Color(0xFF152032), Offset(gx, 0f), Offset(gx, size.height), strokeWidth = 1f)
                    gx += spacing
                }
                var gy = scrollOffsetY % spacing
                while (gy < size.height) {
                    drawLine(Color(0xFF152032), Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1f)
                    gy += spacing
                }
                if (isDragging) {
                    drawCircle(
                        color = LinxColors.Cyan.copy(alpha = 0.25f),
                        radius = 22f,
                        center = Offset(cursorX, cursorY)
                    )
                }
                // Subtle standby dot only when X11 is offline
                drawCircle(color = Color.White, radius = 6f, center = Offset(cursorX, cursorY))
                drawCircle(color = Color(0xFF0A0D12), radius = 6f, center = Offset(cursorX, cursorY), style = Stroke(width = 2f))
            }
        }

        // LAYER 4: Startup Status Card (shown while waiting for Firefox/X11 window to map)
        if (isExpectingWindow && x11Windows.isEmpty()) {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = LinxColors.Surface.copy(alpha = 0.94f)),
                border = BorderStroke(1.dp, LinxColors.Border),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator(
                        color = LinxColors.Cyan,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(26.dp)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Starting $activeAppName...",
                        color = LinxColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (x11Active) "Display ${vpW}×${vpH} ready · Mapping window" else "Initializing X11 display",
                        color = LinxColors.TextSecondary,
                        fontSize = 11.5.sp
                    )
                    if (waitSeconds >= 5) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Surface(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                waitSeconds = 0
                                onRestartX11App()
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = LinxColors.Cyan.copy(alpha = 0.16f),
                            border = BorderStroke(0.8.dp, LinxColors.Cyan)
                        ) {
                            Text(
                                text = "Reload Display",
                                color = LinxColors.Cyan,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }
        }

        // Standby Telemetry Pill (when opening pure Trackpad Surface without X11)
        if (!x11Active && !isExpectingWindow) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = LinxColors.Surface.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, LinxColors.Border),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 16.dp, start = 16.dp, end = 16.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(
                        text = "$activeAppName · ${if (inputMode == InputMode.TRACKPAD) "Trackpad" else "Touch"}",
                        color = LinxColors.Cyan,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.5.sp
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(lastEventLabel, color = LinxColors.TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            }
        }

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
                    .width(190.dp)
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text("Right Click Ready", color = LinxColors.Emerald, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Dismiss",
                        color = LinxColors.TextPrimary,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { contextMenuPos = null }
                            .padding(vertical = 6.dp)
                    )
                }
            }
        }

        // LAYER 5: Running X11 Windows & App Switcher Sheet
        if (showAppSwitcher) {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = LinxColors.Surface.copy(alpha = 0.96f)),
                border = BorderStroke(1.dp, LinxColors.Border),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 78.dp, start = 20.dp, end = 20.dp)
                    .width(460.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "ACTIVE WINDOWS (${x11Windows.size})",
                            color = LinxColors.Cyan,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp
                        )
                        Surface(
                            onClick = {
                                showAppSwitcher = false
                                onRestartX11App()
                            },
                            shape = RoundedCornerShape(8.dp),
                            color = LinxColors.SurfaceElevated
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Refresh, null, tint = LinxColors.Cyan, modifier = Modifier.size(13.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Reload X11", color = LinxColors.TextPrimary, fontSize = 10.5.sp)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    if (x11Windows.isEmpty()) {
                        Text(
                            text = "No mapped X11 windows yet",
                            color = LinxColors.TextSecondary,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )
                    }
                    x11Windows.forEach { win ->
                        Surface(
                            onClick = {
                                LinxSurfaceBridge.focusWindow(inputSockPath, win.id)
                                showAppSwitcher = false
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = if (win.active) LinxColors.Cyan.copy(alpha = 0.16f) else LinxColors.SurfaceElevated,
                            border = BorderStroke(1.dp, if (win.active) LinxColors.Cyan else LinxColors.Border),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = win.title,
                                    color = LinxColors.TextPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = { LinxSurfaceBridge.closeWindow(inputSockPath, win.id) },
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(Icons.Rounded.Close, "Close", tint = LinxColors.Rose, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(
                            onClick = {
                                showAppSwitcher = false
                                onOpenTerminal()
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = LinxColors.SurfaceElevated,
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(modifier = Modifier.padding(11.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Terminal, null, tint = LinxColors.TerminalGreen, modifier = Modifier.size(17.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Terminal", color = LinxColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Surface(
                            onClick = {
                                showAppSwitcher = false
                                onGoHome()
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = LinxColors.SurfaceElevated,
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(modifier = Modifier.padding(11.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Home, null, tint = LinxColors.Cyan, modifier = Modifier.size(17.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Linx Home", color = LinxColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }

            // LAYER 6: Floating Right-Edge Sidekick Handle (1-tap Keyboard + Draggable Vertically + Quick Drawer)
            val handleAlpha = if (hudActive || sidekickOpen || keyboardVisible || showAppSwitcher) 0.94f else 0.48f
            val sidekickYOffsetPx = ((viewHeight - with(density) { 120.dp.toPx() }).coerceAtLeast(16f) * sidekickYFraction)
                .roundToInt()
                .coerceAtLeast(16)

            if (sidekickOpen) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                    Surface(
                        shape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp),
                        color = LinxColors.Surface.copy(alpha = 0.96f),
                        border = BorderStroke(0.9.dp, LinxColors.Cyan.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .width(164.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "LINX",
                                    color = LinxColors.Cyan,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.2.sp
                                )
                                Surface(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        sidekickOpen = false
                                    },
                                    shape = CircleShape,
                                    color = LinxColors.SurfaceElevated
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ChevronRight,
                                        contentDescription = "Collapse Sidekick",
                                        tint = LinxColors.TextSecondary,
                                        modifier = Modifier.padding(4.dp).size(16.dp)
                                    )
                                }
                            }
                            HorizontalDivider(color = LinxColors.Border.copy(alpha = 0.55f), modifier = Modifier.padding(vertical = 2.dp))
                            SidekickDrawerAction(
                                icon = if (keyboardVisible) Icons.Rounded.KeyboardHide else Icons.Rounded.Keyboard,
                                label = if (keyboardVisible) "Hide Keyboard" else "Keyboard",
                                highlighted = keyboardVisible
                            ) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                hudInteractionTick++
                                showAppSwitcher = false
                                sidekickOpen = false
                                keyboardVisible = !keyboardVisible
                                if (keyboardVisible) x11InputViewRef?.showKeyboard() else x11InputViewRef?.hideKeyboard()
                            }
                            SidekickDrawerAction(
                                icon = if (inputMode == InputMode.TRACKPAD) Icons.Rounded.Mouse else Icons.Rounded.TouchApp,
                                label = if (inputMode == InputMode.TRACKPAD) "Trackpad" else "Direct Touch",
                                highlighted = inputMode == InputMode.TRACKPAD
                            ) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                hudInteractionTick++
                                inputMode = if (inputMode == InputMode.TRACKPAD) InputMode.DIRECT_TOUCH else InputMode.TRACKPAD
                            }
                            SidekickDrawerAction(
                                icon = Icons.Rounded.Apps,
                                label = if (x11Windows.isNotEmpty()) "Apps (${x11Windows.size})" else "Apps",
                                highlighted = showAppSwitcher
                            ) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                hudInteractionTick++
                                sidekickOpen = false
                                if (keyboardVisible) {
                                    keyboardVisible = false
                                    x11InputViewRef?.hideKeyboard()
                                }
                                showAppSwitcher = !showAppSwitcher
                            }
                            SidekickDrawerAction(
                                icon = Icons.Rounded.ScreenRotation,
                                label = if (isLandscape) "Portrait" else "Landscape"
                            ) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                hudInteractionTick++
                                sidekickOpen = false
                                orientationLock = if (isLandscape) 1 else 2
                            }
                            SidekickDrawerAction(
                                icon = Icons.Rounded.Terminal,
                                label = "Terminal"
                            ) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                sidekickOpen = false
                                onOpenTerminal()
                            }
                            SidekickDrawerAction(
                                icon = Icons.Rounded.Home,
                                label = "Home"
                            ) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                sidekickOpen = false
                                onGoHome()
                            }
                        }
                    }
                }
            } else {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                    Surface(
                        shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
                        color = LinxColors.Surface.copy(alpha = handleAlpha),
                        border = BorderStroke(
                            0.8.dp,
                            if (keyboardVisible) LinxColors.Cyan.copy(alpha = 0.85f) else LinxColors.Border.copy(alpha = handleAlpha)
                        ),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset { IntOffset(0, sidekickYOffsetPx) }
                            .pointerInput(Unit) {
                                detectVerticalDragGestures { change, dragAmount ->
                                    change.consume()
                                    val usableH = (viewHeight - 120f).coerceAtLeast(200f)
                                    sidekickYFraction = (sidekickYFraction + dragAmount / usableH).coerceIn(0.08f, 0.88f)
                                    hudInteractionTick++
                                }
                            }
                    ) {
                        Column(
                            modifier = Modifier.padding(start = 5.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            // Subtle vertical drag indicator pill
                            Box(
                                modifier = Modifier
                                    .width(16.dp)
                                    .height(3.dp)
                                    .clip(CircleShape)
                                    .background(LinxColors.TextSecondary.copy(alpha = 0.45f))
                            )
                            // 1-Tap Keyboard Toggle (instant thumb access!)
                            Surface(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    hudInteractionTick++
                                    showAppSwitcher = false
                                    keyboardVisible = !keyboardVisible
                                    if (keyboardVisible) x11InputViewRef?.showKeyboard() else x11InputViewRef?.hideKeyboard()
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = if (keyboardVisible) LinxColors.Cyan.copy(alpha = 0.24f) else Color.Transparent
                            ) {
                                Icon(
                                    imageVector = if (keyboardVisible) Icons.Rounded.KeyboardHide else Icons.Rounded.Keyboard,
                                    contentDescription = "Toggle Keyboard",
                                    tint = if (keyboardVisible) LinxColors.Cyan else LinxColors.TextPrimary,
                                    modifier = Modifier.padding(6.dp).size(19.dp)
                                )
                            }
                            HorizontalDivider(
                                color = LinxColors.Border.copy(alpha = 0.55f),
                                modifier = Modifier.width(18.dp)
                            )
                            // 1-Tap Expand Sidekick Quick Drawer
                            Surface(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    hudInteractionTick++
                                    sidekickOpen = true
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = Color.Transparent
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ChevronLeft,
                                    contentDescription = "Open Sidekick Controls",
                                    tint = LinxColors.Cyan,
                                    modifier = Modifier.padding(5.dp).size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // LAYER 7: Dedicated Desktop Shortcut Strip (Sits cleanly BETWEEN Display and Android Keyboard — covers ZERO app pixels!)
        if (keyboardVisible || imeActuallyOpen) {
            Surface(
                color = LinxColors.Surface,
                border = BorderStroke(0.6.dp, LinxColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ShortcutKeyChip("ESC") { sendX11Key(0xFF1B) }
                    ShortcutKeyChip("TAB") { sendX11Key(0xFF09) }
                    ShortcutKeyChip("CTRL", active = ctrlArmed) { ctrlArmed = !ctrlArmed }
                    ShortcutKeyChip("ALT", active = altArmed) { altArmed = !altArmed }
                    ShortcutKeyChip("◀") { sendX11Key(0xFF51) }
                    ShortcutKeyChip("▲") { sendX11Key(0xFF52) }
                    ShortcutKeyChip("▼") { sendX11Key(0xFF54) }
                    ShortcutKeyChip("▶") { sendX11Key(0xFF53) }
                    ShortcutKeyChip("URL") { LinxSurfaceBridge.sendKeySym(inputSockPath, 'l'.code, 2) }
                    ShortcutKeyChip("+Tab") { LinxSurfaceBridge.sendKeySym(inputSockPath, 't'.code, 2) }
                    ShortcutKeyChip("Close") { LinxSurfaceBridge.sendKeySym(inputSockPath, 'w'.code, 2) }
                    ShortcutKeyChip("Reload") { LinxSurfaceBridge.sendKeySym(inputSockPath, 'r'.code, 2) }
                    ShortcutKeyChip("Paste") {
                        val clip = clipboard.getText()?.text.orEmpty()
                        for (ch in clip) {
                            if (ch == '\n' || ch == '\r') sendX11Key(0xFF0D)
                            else if (ch.code in 0x20..0x7E) sendX11Key(ch.code)
                        }
                    }
                    Surface(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            keyboardVisible = false
                            x11InputViewRef?.hideKeyboard()
                        },
                        shape = RoundedCornerShape(8.dp),
                        color = LinxColors.Cyan.copy(alpha = 0.18f)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardHide,
                            contentDescription = "Hide Keyboard",
                            tint = LinxColors.Cyan,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp).size(16.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SidekickDrawerAction(
    icon: ImageVector,
    label: String,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (highlighted) LinxColors.Cyan.copy(alpha = 0.18f) else Color.Transparent,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (highlighted) LinxColors.Cyan else LinxColors.TextPrimary,
                modifier = Modifier.size(17.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = label,
                color = if (highlighted) LinxColors.Cyan else LinxColors.TextPrimary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun ShortcutKeyChip(
    label: String,
    active: Boolean = false,
    onClick: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
        Surface(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
            shape = RoundedCornerShape(8.dp),
            color = if (active) LinxColors.Cyan.copy(alpha = 0.22f) else LinxColors.SurfaceElevated,
            border = BorderStroke(0.7.dp, if (active) LinxColors.Cyan else LinxColors.Border)
        ) {
            Text(
                text = label,
                color = if (active) LinxColors.Cyan else LinxColors.TextPrimary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
            )
        }
    }
}

@Composable
private fun PillAction(
    icon: ImageVector,
    label: String,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (highlighted) LinxColors.Cyan.copy(alpha = 0.18f) else Color.Transparent
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, label, tint = if (highlighted) LinxColors.Cyan else LinxColors.TextPrimary, modifier = Modifier.size(15.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = label,
                color = if (highlighted) LinxColors.Cyan else LinxColors.TextPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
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
